package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Reading and writing whole files, in one request and as a copy. */
@Timeout(30)
class FilesTest {
    private static final int MIB = 1024 * 1024;
    private static final int CHUNK = 512 * 1024;

    @TempDir
    Path scratch;

    private static byte[] bytes(int size) {
        var out = new byte[size];
        new Random(size).nextBytes(out);
        return out;
    }

    private static SandboxOptions options() {
        return new SandboxOptions();
    }

    /**
     * The files of a sandbox, by path. A folder is {@link #FOLDER} and a link is
     * the path that it leads to. As in a real one, a write in one request
     * replaces a link and needs the folder, while a copy follows the link and
     * makes the folder.
     */
    private static final class Disk implements AutoCloseable {
        static final Object FOLDER = new Object();

        final Map<String, Object> files = new TreeMap<>(Map.of("/", FOLDER, "/work", FOLDER, "/srv", FOLDER, "/srv/deep", FOLDER, "/work/in", "/srv/deep"));
        final FakeHeaven fake = new FakeHeaven().fallback(this::answer);
        private final Map<Long, byte[]> arrived = new TreeMap<>();
        private final AtomicInteger steps = new AtomicInteger();
        /** Whether every second answer to a step of a copy is lost after the sandbox acted on it. */
        boolean lossy;
        /** What a copy out sends in place of the file, or null. */
        byte[] hostile;
        private byte[] stream;
        long count = 1;
        List<String> changed = List.of();
        int mode;

        Sandbox box() {
            return fake.client().sandboxes().get("s");
        }

        /** The path without links in its folders, with {@code ..} as the kernel reads it, or null if a folder is missing. */
        private String real(String path) {
            String at = "/";
            var parts = List.of((path.startsWith("/") ? path : "/work/" + path).split("/"));
            for (int i = 0; i < parts.size(); i++) {
                String part = parts.get(i);
                if (part.isEmpty() || part.equals(".")) continue;
                at = part.equals("..") ? at.substring(0, Math.max(1, at.lastIndexOf('/'))) : (at.equals("/") ? "" : at) + "/" + part;
                if (i == parts.size() - 1) return at;
                if (files.get(at) instanceof String to) at = to;
                if (files.get(at) != FOLDER) return null;
            }
            return at;
        }

        private synchronized Reply answer(Seen r) {
            if (r.path().endsWith("/files")) return direct(r);
            if (r.path().endsWith("/fs")) {
                String path = real(Fields.str(r.json(), "path"));
                Object found = path == null ? null : files.get(path);
                if (found == null) return refusal(404, "path_not_found", "field", "path");
                String kind = found == FOLDER ? "directory" : found instanceof String ? "symlink" : "file";
                return json(200, fields("sandbox", "s", "entry", fields("path", path, "kind", kind, "size", found instanceof byte[] b ? b.length : 4096)));
            }
            if (r.path().endsWith("/transfer")) return step(r);
            return sandbox("running");
        }

        private Reply direct(Seen r) {
            String path = real(r.one("path"));
            if (r.method().equals("POST")) {
                if (path == null || files.get(path) == FOLDER || files.get(path.lastIndexOf('/') == 0 ? "/" : FolderCopy.parent(path)) != FOLDER) {
                    return refusal(409, "file_refused");
                }
                files.put(path, r.body());
                return json(200, Map.of("bytes", r.body().length));
            }
            Object found = path == null ? null : files.get(path);
            if (found instanceof String to) found = files.get(to);
            return found instanceof byte[] b && b.length <= MIB ? new Reply(200, b, Map.of(), false, false) : refusal(409, "file_refused");
        }

        private Reply step(Seen r) {
            var step = Fields.map(r.json(), "transfer");
            boolean in = "unpack".equals(step.get("direction"));
            // A copy cleans up its path before it looks at any link.
            String path = Path.of("/work").resolve(Fields.str(step, "path")).normalize().toString();
            if (files.get(path) instanceof String to) path = to;
            long offset = step.get("offset") instanceof Number n ? n.longValue() : 0;
            byte[] data = new byte[0];
            boolean growing = false;
            switch (Fields.str(step, "step")) {
                case "start" -> {
                    arrived.clear();
                    if (!in && !files.containsKey(path)) return refusal(409, "file_refused");
                    if (!in) stream = hostile != null ? hostile : packed(files.get(path));
                }
                case "chunk" -> {
                    if (in) {
                        arrived.put(offset, Base64.getDecoder().decode(Fields.str(r.json(), "data")));
                    } else {
                        data = Arrays.copyOfRange(stream, (int) Math.min(offset, stream.length), (int) Math.min(offset + CHUNK, stream.length));
                        growing = offset + data.length < stream.length;
                    }
                }
                case "commit" -> {
                    if (in && files.get(path) == FOLDER) return refusal(409, "file_refused");
                    var all = new ByteArrayOutputStream();
                    if (in) arrived.values().forEach(all::writeBytes);
                    assertEquals(sha256(in ? all.toByteArray() : stream), step.get("digest"));
                    if (in) files.put(path, unpacked(all.toByteArray()));
                }
                default -> { }
            }
            if (lossy && steps.getAndIncrement() % 2 == 0) return DROP;
            return json(200, fields("run", "r", "size", offset + data.length, "offset", offset + data.length,
                    "data", Base64.getEncoder().encodeToString(data), "growing", growing, "files", count, "changed", changed));
        }

        private byte[] unpacked(byte[] stream) {
            try (var tar = new Tar.Reader(new GZIPInputStream(new ByteArrayInputStream(stream)))) {
                var file = tar.next();
                assertEquals(List.of(".", Tar.Kind.FILE), List.of(file.name(), file.kind()));
                mode = file.mode();
                byte[] out = tar.content().readAllBytes();
                assertNull(tar.next());
                return out;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /** The requests after the first read of the sandbox, without repeats of a step. */
        List<String> sent() {
            synchronized (fake.seen) {
                return fake.seen.stream().skip(1).map(r -> r.path().endsWith("/transfer") ? Fields.str(Fields.map(r.json(), "transfer"), "step")
                        : r.path().endsWith("/fs") ? r.json().get("op") + " " + r.json().get("path") : r.method() + " files").distinct().toList();
            }
        }

        @Override
        public void close() {
            fake.close();
        }
    }

    private static byte[] packed(Object found) {
        boolean folder = found == Disk.FOLDER;
        return stream(entry(".", folder ? Tar.Kind.FOLDER : Tar.Kind.FILE, folder ? new byte[0] : (byte[]) found));
    }

    private static byte[] entry(String name, Tar.Kind kind, byte[] content) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(Tar.header(new Tar.Entry(name, kind, 0644, Instant.EPOCH, content.length, "")));
        out.writeBytes(content);
        out.writeBytes(new byte[(int) (Tar.padded(content.length) - content.length)]);
        return out.toByteArray();
    }

    private static byte[] stream(byte[]... parts) {
        var out = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(out)) {
            for (byte[] part : parts) gzip.write(part);
            Tar.end(gzip);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aFileOfAnySizeComesBackAsItWasAndOnlyALargeOneGoesAsACopy() {
        for (int size : new int[] {0, 5, MIB, MIB + 1, 3 * MIB + 7}) {
            byte[] data = bytes(size);
            try (var disk = new Disk()) {
                disk.lossy = true;
                var fs = disk.box().fs();
                fs.write("a b.bin", data);
                assertArrayEquals(data, (byte[]) disk.files.get("/work/a b.bin"));
                assertArrayEquals(data, fs.read("/work/a b.bin"));
                if (size <= MIB) {
                    assertEquals(List.of("POST files", "GET files"), disk.sent());
                    assertEquals(3, disk.fake.seen.size());
                } else {
                    assertEquals(List.of("stat .", "stat /work/a b.bin", "start", "chunk", "commit", "GET files"), disk.sent());
                    // As a write in one request makes it.
                    assertEquals(0600, disk.mode);
                }
            }
        }
    }

    @Test
    void aWriteWhoseAnswerIsLostIsNeverMadeInAnotherWay() {
        try (var fake = new FakeHeaven(sandbox("running")).fallback(r -> DROP)) {
            var fs = fake.client().sandboxes().get("s").fs();
            var e = assertThrows(HeavenException.class, () -> fs.write("/work/a", bytes(MIB), options().idempotencyKey("mine")));
            assertEquals(List.of("no_answer", true, "mine"), List.of(e.code(), e.outcomeUnknown(), e.idempotencyKey()));
            assertTrue(fake.seen.stream().skip(1).allMatch(r -> r.path().endsWith("/files") && "mine".equals(r.key())), fake.lines().toString());
            assertEquals(7, fake.seen.size());
        }
        // The copy arrived, and what became of it is not known.
        Function<Seen, Reply> committing = r -> {
            if (r.path().endsWith("/fs")) {
                return r.json().get("path").equals("/work/.") ? json(200, fields("sandbox", "s", "entry", fields("path", "/work", "kind", "directory", "size", 1)))
                        : refusal(404, "path_not_found");
            }
            return "commit".equals(Fields.map(r.json(), "transfer").get("step")) ? DROP : json(200, fields("run", "r"));
        };
        try (var fake = new FakeHeaven(sandbox("running")).fallback(committing)) {
            var fs = fake.client().sandboxes().get("s").fs();
            var e = assertThrows(HeavenException.class, () -> fs.write("/work/a", bytes(MIB + 1)));
            assertEquals(List.of("no_answer", true), List.of(e.code(), e.outcomeUnknown()));
            assertNull(e.idempotencyKey());
            assertTrue(fake.seen.stream().noneMatch(r -> r.path().endsWith("/files")), fake.lines().toString());
            assertEquals(1, fake.seen.stream().filter(r -> r.path().endsWith("/transfer")).map(r -> Fields.map(r.json(), "transfer").get("id")).distinct().count());
        }
    }

    @Test
    void aKeyOfTheCallersIsUsedOrRefusedAndNeverForgotten() {
        try (var disk = new Disk()) {
            var fs = disk.box().fs();
            fs.write("a", bytes(5), options().idempotencyKey("mine"));
            assertEquals("mine", disk.fake.last().key());
            var e = assertThrows(IllegalArgumentException.class, () -> fs.write("a", bytes(MIB + 1), options().idempotencyKey("mine")));
            assertTrue(e.getMessage().contains("Nothing was sent"), e.getMessage());
            for (int size : new int[] {5, MIB + 1}) {
                assertThrows(IllegalArgumentException.class, () -> fs.write("a", bytes(size), options().parents(true)));
                assertThrows(NullPointerException.class, () -> fs.write("a", null));
            }
            assertEquals(2, disk.fake.seen.size());
        }
    }

    @Test
    void aLargeWriteNeverFollowsALinkOrTakesTheNameOfAFolder() {
        byte[] large = bytes(MIB + 1);
        try (var disk = new Disk()) {
            disk.files.put("/srv/kept", bytes(3));
            disk.files.put("/work/link", "/srv/kept");
            disk.files.put("/work/nowhere", "/srv/none");
            disk.files.put("/work/empty", Disk.FOLDER);
            var before = Map.copyOf(disk.files);
            var fs = disk.box().fs();
            for (var bad : Map.of("/work/link", "is a link", "nowhere", "is a link", "/work/empty", "is a folder", "/work/new/", "is not the path of a file",
                    "/work/new/.", "is not the path of a file", "..", "is not the path of a file", "", "is not the path of a file").entrySet()) {
                var e = assertThrows(HeavenException.class, () -> fs.write(bad.getKey(), large), bad.getKey());
                assertEquals(List.of("file_refused", false), List.of(e.code(), e.outcomeUnknown()), bad.getKey());
                assertTrue(e.getMessage().startsWith(bad.getKey() + " " + bad.getValue()), e.getMessage());
            }
            // The folder has to be there, as for a small file.
            assertEquals("path_not_found", assertThrows(HeavenException.class, () -> fs.write("/work/none/a", large)).code());
            assertEquals(before, disk.files);
            assertTrue(disk.sent().stream().allMatch(sent -> sent.startsWith("stat ")), disk.sent().toString());

            // Links and .. on the way mean what they mean to a write in one request, also outside /work.
            for (var path : Map.of("/srv/a", "/srv/a", "/work/in/b", "/srv/deep/b", "in/../c", "/srv/c", "/d", "/d").entrySet()) {
                fs.write(path.getKey(), large);
                assertArrayEquals(large, (byte[]) disk.files.get(path.getValue()), path.getKey());
                fs.write(path.getKey(), bytes(4));
                assertArrayEquals(bytes(4), (byte[]) disk.files.get(path.getValue()), path.getKey());
            }
            assertEquals(before.size() + 4, disk.files.size());
        }
    }

    @Test
    void aReadSaysWhatIsWrongWithAPathAndSendsNoCopyForIt() {
        try (var disk = new Disk()) {
            byte[] large = bytes(2 * MIB);
            disk.files.put("/srv/deep/large", large);
            disk.files.put("/work/link", "/srv/deep/large");
            disk.files.put("/work/loop", "/srv");
            var fs = disk.box().fs();
            assertEquals("path_not_found", assertThrows(HeavenException.class, () -> fs.read("/work/none")).code());
            var e = assertThrows(HeavenException.class, () -> fs.read("/srv"));
            assertEquals(List.of("file_refused", "/srv is a folder."), List.of(e.code(), e.getMessage()));
            assertEquals(List.of("GET files", "stat /work/none", "stat /srv"), disk.sent());
            // A link to a folder only shows in the copy, which then ends.
            e = assertThrows(HeavenException.class, () -> fs.read("/work/loop"));
            assertEquals(List.of("file_refused", "/work/loop is a folder."), List.of(e.code(), e.getMessage()));
            assertEquals(List.of("start", "chunk", "abort"), disk.sent().subList(4, 7));
            assertArrayEquals(large, fs.read("link"));
            assertArrayEquals(large, fs.read("in/../deep/large"));
        }
        // Another refusal is not about the size.
        for (var refusal : List.of(refusal(403, "permission_missing", "permission", "files"), refusal(409, "wrong_state"), refusal(404, "not_found"))) {
            try (var fake = new FakeHeaven(sandbox("running"), refusal)) {
                assertThrows(HeavenException.class, () -> fake.client().sandboxes().get("s").fs().read("/work/a"));
                assertEquals(2, fake.seen.size());
            }
        }
    }

    @Test
    void aReadReturnsOnlyOneWholeFileWhateverTheSandboxSends() {
        byte[] data = bytes(2 * MIB);
        try (var disk = new Disk()) {
            disk.files.put("/work/a", data);
            disk.hostile = stream(entry(".", Tar.Kind.FILE, new byte[]{1}));
            disk.changed = List.of(".");
            assertEquals("file_refused", assertThrows(HeavenException.class, () -> disk.box().fs().read("a")).code());
        }
        byte[] file = entry(".", Tar.Kind.FILE, data);
        byte[] whole = stream(file);
        byte[] huge = Tar.header(new Tar.Entry(".", Tar.Kind.FILE, 0644, Instant.EPOCH, 3L << 30, ""));
        byte[] promised = Tar.header(new Tar.Entry(".", Tar.Kind.FILE, 0644, Instant.EPOCH, Integer.MAX_VALUE - 100L, ""));
        for (var bad : Map.of("is not valid in a folder copy", stream(file, entry("b", Tar.Kind.FILE, data)), "is too large to read into memory", stream(huge),
                "The copy is damaged", stream(promised), "The copy is damaged.", Arrays.copyOf(whole, whole.length / 2), "The copy is not complete",
                stream()).entrySet()) {
            try (var disk = new Disk()) {
                disk.files.put("/work/a", data);
                disk.hostile = bad.getValue();
                var e = assertThrows(HeavenException.class, () -> disk.box().fs().read("a"), bad.getKey());
                assertEquals("file_refused", e.code(), bad.getKey());
                assertTrue(e.getMessage().contains(bad.getKey()), e.getMessage());
                assertEquals("abort", disk.sent().get(disk.sent().size() - 1));
            }
        }
        try (var disk = new Disk()) {
            disk.files.put("/work/a", data);
            disk.count = 0;
            assertEquals("file_refused", assertThrows(HeavenException.class, () -> disk.box().fs().read("a")).code());
        }
    }

    @Test
    void copiesToAndFromThisComputerAreTheUploadAndTheDownload() throws IOException {
        Path source = Files.writeString(scratch.resolve("a.txt"), "one file"), target = scratch.resolve("deeper/b.txt");
        try (var disk = new Disk()) {
            var fs = disk.box().fs();
            assertEquals(new SandboxCopy(1, List.of(), List.of()), fs.copyFromLocal(source, "/srv/a.txt"));
            assertArrayEquals("one file".getBytes(StandardCharsets.UTF_8), (byte[]) disk.files.get("/srv/a.txt"));
            assertEquals(new SandboxCopy(1, List.of(), List.of()), fs.copyToLocal("/srv/a.txt", target));
            assertEquals("one file", Files.readString(target));
            // A file does not take the place of a folder, and nothing is left beside it.
            Path folder = Files.createDirectories(scratch.resolve("folder"));
            assertEquals("file_refused", assertThrows(HeavenException.class, () -> fs.copyToLocal("/srv/a.txt", folder)).code());
            assertThrows(HeavenException.class, () -> fs.copyFromLocal(source, "/srv/deep"));
            assertSame(Disk.FOLDER, disk.files.get("/srv/deep"));
        }
        try (var names = Files.list(scratch)) {
            assertEquals(List.of("a.txt", "deeper", "folder"), names.map(p -> p.getFileName().toString()).sorted().toList());
        }
    }
}
