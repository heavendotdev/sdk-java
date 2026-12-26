package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/** What a copy writes on this computer, whatever the sandbox sends. */
@DisabledOnOs(value = OS.WINDOWS, disabledReason = "it needs links and permissions")
class FolderTest {
    private static final int CHUNK = 512 * 1024;
    private static final Instant ONE = Instant.ofEpochSecond(1);

    @TempDir
    Path scratch;

    /** One entry of a stream as a sandbox could make it, honest or not. */
    private record Item(char type, String name, String content) {}

    private static final Item TOP = new Item('5', ".", "");

    private static Item folder(String name) {
        return new Item('5', name, "");
    }

    private static Item file(String name, String content) {
        return new Item('0', name, content);
    }

    private static Item link(String name, String target) {
        return new Item('2', name, target);
    }

    private static byte[] stream(byte[]... parts) {
        try {
            var out = new ByteArrayOutputStream();
            try (var gzip = new GZIPOutputStream(out)) {
                for (byte[] part : parts) gzip.write(part);
                Tar.end(gzip);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] entry(Item item) {
        byte[] content = item.type == '0' ? item.content.getBytes(StandardCharsets.UTF_8) : new byte[0];
        String target = item.type == '2' || item.type == '1' ? item.content : "";
        var out = new ByteArrayOutputStream();
        out.writeBytes(Tar.header(item.name, item.type, item.type == '5' ? 0755 : 0644, ONE, content.length, target));
        out.writeBytes(content);
        out.writeBytes(new byte[(int) (Tar.padded(content.length) - content.length)]);
        return out.toByteArray();
    }

    private static byte[] stream(Item... items) {
        return stream(Stream.of(items).map(FolderTest::entry).toArray(byte[][]::new));
    }

    /** A USTAR header without a PAX record, with a raw name and an optional prefix. */
    private static byte[] ustar(byte[] name, String prefix, char type, int size) {
        var b = new byte[Tar.BLOCK];
        System.arraycopy(name, 0, b, 0, name.length);
        put(b, 100, "0000644");
        put(b, 108, "0000000");
        put(b, 116, "0000000");
        put(b, 124, String.format("%011o", size));
        put(b, 136, String.format("%011o", 1));
        put(b, 148, "        ");
        b[156] = (byte) type;
        put(b, 257, "ustar\u000000");
        put(b, 345, prefix);
        long sum = 0;
        for (byte x : b) sum += x & 0xff;
        put(b, 148, String.format("%06o", sum));
        b[154] = 0;
        return b;
    }

    private static void put(byte[] b, int at, String value) {
        byte[] raw = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(raw, 0, b, at, raw.length);
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A sandbox that holds one stream. Every second answer is lost, after the
     * sandbox acted on it.
     */
    private static final class Holding implements AutoCloseable {
        final FakeHeaven fake = new FakeHeaven();
        final Map<Long, byte[]> received = new ConcurrentSkipListMap<>();
        final AtomicReference<byte[]> content;
        final AtomicInteger calls = new AtomicInteger();
        final long files;

        Holding(byte[] content, long files) {
            this.content = new AtomicReference<>(content);
            this.files = files;
            fake.fallback(this::answer);
        }

        private Reply answer(Seen r) {
            if (r.method().equals("GET")) return sandbox("running");
            var body = r.json();
            var step = Fields.map(body, "transfer");
            boolean upload = "unpack".equals(step.get("direction"));
            String kind = Fields.str(step, "step");
            long offset = step.get("offset") instanceof Number n ? n.longValue() : 0;
            if (upload && kind.equals("chunk")) received.put(offset, Base64.getDecoder().decode(Fields.str(body, "data")));
            if (upload && kind.equals("commit")) {
                var all = new ByteArrayOutputStream();
                received.values().forEach(all::writeBytes);
                content.set(all.toByteArray());
            }
            if (calls.getAndIncrement() % 2 == 0) return DROP;
            byte[] held = content.get();
            if (kind.equals("commit") && !step.get("digest").equals(sha256(held))) return refusal(409, "file_refused");
            byte[] data = new byte[0];
            if (!upload && kind.equals("chunk")) data = Arrays.copyOfRange(held, (int) Math.min(offset, held.length), (int) Math.min(offset + CHUNK, held.length));
            long end = offset + data.length;
            return json(200, fields("run", "r", "size", held.length, "offset", end, "data", Base64.getEncoder().encodeToString(data),
                    "growing", kind.equals("chunk") && end < held.length, "files", files));
        }

        Sandbox box() {
            return fake.client(9).sandboxes().get("s");
        }

        @Override
        public void close() {
            fake.close();
        }
    }

    /** Everything below a folder: links by where they lead, files by mode and content. */
    private static Map<String, Object> tree(Path folder) throws IOException {
        Map<String, Object> out = new TreeMap<>();
        try (var all = Files.walk(folder)) {
            for (Path path : all.skip(1).toList()) {
                String name = folder.relativize(path).toString();
                if (Files.isSymbolicLink(path)) {
                    out.put(name, Files.readSymbolicLink(path).toString());
                } else {
                    String mode = PosixFilePermissions.toString(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS));
                    out.put(name, List.of(mode, Files.isRegularFile(path) ? HexFormat.of().formatHex(Files.readAllBytes(path)) : "/"));
                }
            }
        }
        return out;
    }

    @Test
    void aFolderComesBackAsItWasAlsoWhenAnswersAreLost() throws IOException {
        Path source = scratch.resolve("source"), target = scratch.resolve("target");
        String longName = "n".repeat(120);
        Files.createDirectories(source.resolve(longName));
        Files.writeString(source.resolve(longName).resolve("é"), "deep");
        Files.setPosixFilePermissions(source.resolve(longName).resolve("é"), PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.createFile(source.resolve("zero"));
        var past = FileTime.from(Instant.ofEpochSecond(-6));
        Files.setLastModifiedTime(source.resolve("zero"), past);
        var exact = FileTime.from(Instant.ofEpochSecond(1_700_000_000, 123_456_000));
        var big = new ByteArrayOutputStream();
        for (int i = 0; i < 60_000; i++) big.writeBytes(HexFormat.of().parseHex(sha256(Integer.toString(i).getBytes(StandardCharsets.US_ASCII))));
        Files.write(source.resolve("big"), big.toByteArray());
        Files.setLastModifiedTime(source.resolve("big"), exact);
        Files.createSymbolicLink(source.resolve("link"), Path.of("/etc/passwd"));
        Files.createDirectory(source.resolve("empty"));
        Files.setPosixFilePermissions(source.resolve("empty"), PosixFilePermissions.fromString("r-x------"));
        try (var held = new Holding(new byte[0], 4)) {
            var box = held.box();
            assertEquals(new SandboxCopy(4, List.of(), List.of()), box.upload(source, "app"));
            Files.createDirectory(target);
            Files.writeString(target.resolve("mine"), "stays");
            assertEquals(new SandboxCopy(4, List.of(), List.of()), box.download("app", target));
            assertFalse(steps(held.fake).contains("abort"));
        }
        assertEquals(past, Files.getLastModifiedTime(target.resolve("zero"), LinkOption.NOFOLLOW_LINKS));
        assertEquals(exact, Files.getLastModifiedTime(target.resolve("big"), LinkOption.NOFOLLOW_LINKS));
        assertEquals("stays", Files.readString(target.resolve("mine")));
        Files.delete(target.resolve("mine"));
        assertEquals(tree(source), tree(target));
        try (var names = Files.list(scratch)) {
            assertEquals(List.of("source", "target"), names.map(p -> p.getFileName().toString()).sorted().toList());
        }
    }

    /** The cases of contract.json that all SDKs share. The disk under the test says which result is right. */
    @Test
    void namesThatMeetOnThisDiskLeaveTheFirstAndNameTheOthers() throws IOException {
        List<?> cases;
        try (var in = FolderTest.class.getResourceAsStream("/contract.json")) {
            cases = (List<?>) Fields.map(Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8))).get("folders");
        }
        assertFalse(cases.isEmpty());
        for (Object each : cases) {
            var c = Fields.map(each);
            String what = Fields.str(c, "name");
            Path probe = Files.createTempDirectory(scratch, "probe"), target = Files.createTempDirectory(scratch, "target");
            var alike = (List<?>) c.get("alike");
            Files.createFile(probe.resolve((String) alike.get(0)));
            var want = Fields.map(c, Files.exists(probe.resolve((String) alike.get(1)), LinkOption.NOFOLLOW_LINKS) ? "together" : "apart");
            for (Object e : (List<?>) c.get("here")) Files.writeString(target.resolve((String) ((List<?>) e).get(0)), (String) ((List<?>) e).get(1));
            var items = new ArrayList<>(List.of(TOP));
            for (Object e : (List<?>) c.get("sent")) {
                String name = (String) ((List<?>) e).get(0), content = (String) ((List<?>) e).get(1);
                items.add(content.equals("/") ? folder(name) : content.startsWith("-> ") ? link(name, content.substring(3)) : file(name, content));
            }
            try (var held = new Holding(stream(items.toArray(Item[]::new)), items.stream().filter(i -> i.type != '5').count())) {
                var copied = held.box().download("app", target);
                assertEquals(((Number) want.get("files")).longValue(), copied.files(), what);
                assertEquals(want.get("skipped"), copied.skipped(), what);
                assertEquals(List.of(), copied.changed(), what);
            }
            var holds = Fields.map(want, "holds");
            for (var e : holds.entrySet()) {
                Path path = target.resolve(e.getKey());
                assertEquals(e.getValue(), Files.isSymbolicLink(path) ? "-> " + Files.readSymbolicLink(path)
                        : Files.isDirectory(path) ? "/" : Files.readString(path), what + ": " + e.getKey());
            }
            assertEquals(holds.size(), tree(target).size(), what);
        }
    }

    @Test
    void aSingleFileComesBackUnderItsNewName() throws IOException {
        Path source = scratch.resolve("a.txt"), target = scratch.resolve("deeper/b.txt");
        Files.writeString(source, "one file");
        try (var held = new Holding(new byte[0], 1)) {
            var box = held.box();
            assertEquals(1, box.upload(source, "a.txt").files());
            assertEquals(1, box.download("a.txt", target).files());
        }
        assertEquals("one file", Files.readString(target));
        // A name that does not fit USTAR alone, as the sandbox writes it when the time has no fraction of a second.
        String longName = "d".repeat(80) + "/" + "f".repeat(80);
        byte[] raw = stream(entry(TOP), entry(folder("d".repeat(80))),
                ustar(("f".repeat(80)).getBytes(StandardCharsets.US_ASCII), "d".repeat(80), '0', 2), "hi".getBytes(StandardCharsets.US_ASCII),
                new byte[Tar.BLOCK - 2]);
        try (var held = new Holding(raw, 1)) {
            held.box().download("app", scratch.resolve("long"));
        }
        assertEquals("hi", Files.readString(scratch.resolve("long").resolve(longName)));
    }

    /** A stream that must be refused, the files an honest commit would promise for it, and why it is refused. */
    private record Hostile(byte[] stream, long files, String why) {}

    private static final String INVALID = "is not valid in a folder copy";

    @Test
    void nothingIsWrittenOutsideTheTargetWhateverTheStreamAndTheLinksInItSay() throws IOException {
        byte[] whole = stream(TOP, file("new", "x".repeat(5000)));
        Map<String, Hostile> cases = new TreeMap<>();
        cases.put("a way up", new Hostile(stream(TOP, file("../evil", "x")), 1, "../evil " + INVALID));
        cases.put("a way up from below", new Hostile(stream(TOP, folder("a"), file("a/../../evil", "x")), 1, INVALID));
        cases.put("a name of its own", new Hostile(stream(TOP, file("/tmp/evil", "x")), 1, INVALID));
        cases.put("a file through a link of the stream", new Hostile(stream(TOP, link("a", "../outside"), file("a/evil", "x")), 2, "a/evil " + INVALID));
        cases.put("a name that turns into a link", new Hostile(stream(TOP, folder("a"), link("a", "../outside"), file("a/evil", "x")), 2, "a " + INVALID));
        cases.put("a link as the target itself", new Hostile(stream(link(".", "outside")), 1, ". " + INVALID));
        cases.put("a hard link", new Hostile(stream(TOP, new Item('1', "a", "../outside/kept")), 1, "a " + INVALID));
        cases.put("a link where a folder has files", new Hostile(stream(TOP, file("new", "x"), link("full", "../outside")), 2,
                "full is a folder with files in it"));
        cases.put("the same name twice", new Hostile(stream(TOP, file("a", "x"), file("a", "y")), 2, "a " + INVALID));
        cases.put("a device", new Hostile(stream(TOP, new Item('3', "dev", "")), 1, "dev " + INVALID));
        cases.put("a pipe", new Hostile(stream(TOP, new Item('6', "fifo", "")), 1, "fifo " + INVALID));
        cases.put("a global header", new Hostile(stream(TOP, new Item('g', "global", "")), 1, "global " + INVALID));
        cases.put("a name that is not UTF-8", new Hostile(stream(entry(TOP), ustar(new byte[] {'a', (byte) 0xff}, "", '0', 0)), 1,
                "has a name that this copy cannot carry"));
        cases.put("a sparse file", new Hostile(stream(entry(TOP), sparse("hole")), 1, "hole " + INVALID));
        cases.put("a dot inside a name", new Hostile(stream(TOP, folder("a"), file("a/./b", "x")), 1, "a/./b " + INVALID));
        cases.put("an empty part of a name", new Hostile(stream(TOP, folder("a"), file("a//b", "x")), 1, "a//b " + INVALID));
        cases.put("a stream cut short", new Hostile(Arrays.copyOf(whole, whole.length / 2), 1, "The copy is damaged"));
        cases.put("not gzip", new Hostile("not a stream".getBytes(StandardCharsets.US_ASCII), 1, "The copy is damaged"));
        cases.put("fewer files than were promised", new Hostile(stream(TOP, file("new", "x"), folder("b")), 2, "The copy is not complete"));
        for (var c : cases.entrySet()) {
            Path top = Files.createDirectory(scratch.resolve(c.getKey().replace(' ', '-')));
            Files.createDirectory(top.resolve("outside"));
            Files.createDirectories(top.resolve("target/full"));
            Files.writeString(top.resolve("target/full/mine"), "x");
            var before = tree(top);
            try (var held = new Holding(c.getValue().stream(), c.getValue().files())) {
                var e = assertThrows(HeavenException.class, () -> held.box().download("app", top.resolve("target")), c.getKey());
                assertEquals("file_refused", e.code(), c.getKey() + ": " + e.getMessage());
                assertTrue(e.getMessage().contains(c.getValue().why()), c.getKey() + ": " + e.getMessage());
            }
            assertEquals(before, tree(top), c.getKey());
        }

        // Links that are in the target already are replaced, not followed.
        Path top = Files.createDirectory(scratch.resolve("links"));
        Files.createDirectory(top.resolve("outside"));
        Files.writeString(top.resolve("outside/kept"), "x");
        var before = tree(top.resolve("outside"));
        Path target = Files.createDirectory(top.resolve("target"));
        Files.createSymbolicLink(target.resolve("a"), Path.of("../outside"));
        Files.createSymbolicLink(target.resolve("b"), Path.of("../outside/kept"));
        try (var held = new Holding(stream(TOP, folder("a"), file("a/kept", "new"), file("b", "new"), link("c", "../outside/kept")), 3)) {
            held.box().download("app", target);
        }
        assertEquals(before, tree(top.resolve("outside")));
        var hex = HexFormat.of();
        assertEquals(Map.of("a", List.of("rwxr-xr-x", "/"), "a/kept", List.of("rw-r--r--", hex.formatHex("new".getBytes(StandardCharsets.US_ASCII))),
                "b", List.of("rw-r--r--", hex.formatHex("new".getBytes(StandardCharsets.US_ASCII))), "c", "../outside/kept"), tree(target));
    }

    /** A file that a PAX record calls sparse. */
    private static byte[] sparse(String name) {
        String record = " GNU.sparse.major=1\n";
        record = (record.length() + 2) + record;
        byte[] pax = record.getBytes(StandardCharsets.US_ASCII);
        var out = new ByteArrayOutputStream();
        out.writeBytes(ustar("PaxHeaders".getBytes(StandardCharsets.US_ASCII), "", 'x', pax.length));
        out.writeBytes(pax);
        out.writeBytes(new byte[(int) (Tar.padded(pax.length) - pax.length)]);
        out.writeBytes(ustar(name.getBytes(StandardCharsets.US_ASCII), "", '0', 0));
        return out.toByteArray();
    }

    @Test
    void aTimeKeepsItsFractionAndATimeBefore1970ItsSecond() throws IOException {
        var out = new ByteArrayOutputStream();
        out.writeBytes(entry(TOP));
        for (var t : List.of(Instant.ofEpochSecond(-6, 500_000_000), Instant.ofEpochSecond(1_700_000_000, 123_456_789))) {
            out.writeBytes(Tar.header("t" + t.getEpochSecond(), '0', 0644, t, 0, ""));
        }
        try (var held = new Holding(stream(out.toByteArray()), 2)) {
            held.box().download("app", scratch.resolve("times"));
        }
        assertEquals(Instant.ofEpochSecond(-6), Files.getLastModifiedTime(scratch.resolve("times/t-6")).toInstant());
        // The stream carries microseconds, as the sandbox keeps them.
        assertEquals(Instant.ofEpochSecond(1_700_000_000, 123_456_000), Files.getLastModifiedTime(scratch.resolve("times/t1700000000")).toInstant());
        assertEquals("-5.500000", Tar.seconds(Instant.ofEpochSecond(-6, 500_000_000)));
    }

    @Test
    void anUploadThatTheSandboxDidNotWriteWholeIsAnError() throws IOException {
        Path source = Files.createDirectories(scratch.resolve("source/a"));
        Files.writeString(source.resolve("b"), "x");
        try (var held = new Holding(new byte[0], 0)) {
            var e = assertThrows(HeavenException.class, () -> held.box().upload(scratch.resolve("source"), "app"));
            assertEquals("file_refused", e.code());
            assertTrue(e.getMessage().contains("the sandbox wrote 0 of 1 files"), e.getMessage());
        }
        try (var held = new Holding(new byte[0], 0)) {
            var e = assertThrows(UncheckedIOException.class, () -> held.box().upload(scratch.resolve("missing"), "app"));
            assertInstanceOf(java.nio.file.NoSuchFileException.class, e.getCause());
            assertEquals(1, held.fake.seen.size());
        }
    }

    /**
     * Interrupt {@code copy} while Heaven holds its chunk at offset 0, and
     * return what it threw. The interrupt comes once {@code chunks} chunk
     * requests have arrived: all that the copy sends while that chunk waits.
     * Everything the copy sent before the interrupt has then arrived, so what
     * arrives later is what the copy sent after it.
     */
    private static HeavenException interrupted(FakeHeaven fake, int chunks, Executable copy) throws Exception {
        var arrived = new CountDownLatch(chunks);
        var release = new CountDownLatch(1);
        fake.fallback(r -> {
            if (r.method().equals("GET")) return sandbox("running");
            var step = Fields.map(r.json(), "transfer");
            if ("chunk".equals(step.get("step"))) {
                arrived.countDown();
                if (((Number) step.get("offset")).longValue() == 0) {
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
            // A chunk with something in it, so that no reader asks again.
            return json(200, fields("run", "r", "offset", 1, "data", "eA==", "growing", true));
        });
        var thrown = new AtomicReference<Throwable>();
        var flag = new AtomicReference<Boolean>();
        var thread = new Thread(() -> {
            try {
                copy.execute();
            } catch (Throwable e) {
                thrown.set(e);
            }
            flag.set(Thread.currentThread().isInterrupted());
        });
        thread.start();
        arrived.await();
        thread.interrupt();
        thread.join();
        release.countDown();
        assertTrue(flag.get(), "the interrupt was lost");
        return assertInstanceOf(HeavenException.class, thrown.get());
    }

    private static List<String> steps(FakeHeaven fake) {
        synchronized (fake.seen) {
            var out = new ArrayList<String>();
            for (var r : fake.seen) if (r.method().equals("POST")) out.add(Fields.str(Fields.map(r.json(), "transfer"), "step"));
            return out;
        }
    }

    @Test
    void aCopyOnAnInterruptedThreadSendsNothing() throws Exception {
        Path source = Files.createDirectories(scratch.resolve("quiet"));
        Files.writeString(source.resolve("a"), "x");
        Path target = Files.createDirectories(scratch.resolve("still"));
        var before = tree(scratch);
        try (var fake = new FakeHeaven(sandbox("running"))) {
            var box = fake.client().sandboxes().get("s");
            fake.fallback(r -> json(200, fields("run", "r")));
            Thread.currentThread().interrupt();
            try {
                assertEquals("interrupted", assertThrows(HeavenException.class, () -> box.upload(source, "app")).code());
                assertTrue(Thread.currentThread().isInterrupted(), "the upload lost the interrupt");
                assertEquals("interrupted", assertThrows(HeavenException.class, () -> box.download("app", target)).code());
                assertTrue(Thread.currentThread().isInterrupted(), "the download lost the interrupt");
            } finally {
                Thread.interrupted();
            }
            assertEquals(List.of(), steps(fake));
        }
        assertEquals(before, tree(scratch));
    }

    @Test
    void anInterruptedCopyStopsAndChangesNothing() throws Exception {
        Path source = Files.createDirectories(scratch.resolve("source"));
        Files.writeString(source.resolve("a"), "x");
        try (var fake = new FakeHeaven(sandbox("running"))) {
            var box = fake.client().sandboxes().get("s");
            // The small folder is one chunk, and the upload waits for it.
            assertEquals("interrupted", interrupted(fake, 1, () -> box.upload(source, "app")).code());
            assertEquals(List.of("start", "chunk", "abort"), steps(fake));
        }
        Path target = Files.createDirectories(scratch.resolve("target"));
        Files.writeString(target.resolve("mine"), "stays");
        var before = tree(scratch);
        try (var fake = new FakeHeaven(sandbox("running"))) {
            var box = fake.client().sandboxes().get("s");
            // The download asks for AT_ONCE chunks and waits for the first.
            assertEquals("interrupted", interrupted(fake, FolderCopy.AT_ONCE, () -> box.download("app", target)).code());
            // After the interrupt only the abort arrives: no chunk is asked
            // for again or anew, and nothing is committed.
            var sent = steps(fake);
            var expected = new ArrayList<String>(List.of("start"));
            for (int i = 0; i < FolderCopy.AT_ONCE; i++) expected.add("chunk");
            expected.add("abort");
            assertEquals(expected, sent);
            var offsets = new ArrayList<Long>();
            synchronized (fake.seen) {
                for (var r : fake.seen) {
                    var step = r.method().equals("POST") ? Fields.map(r.json(), "transfer") : Map.<String, Object>of();
                    if ("chunk".equals(step.get("step"))) offsets.add(((Number) step.get("offset")).longValue());
                }
            }
            offsets.sort(null);
            var asked = new ArrayList<Long>();
            for (int i = 0; i < FolderCopy.AT_ONCE; i++) asked.add((long) i * FolderCopy.CHUNK);
            assertEquals(asked, offsets);
        }
        assertEquals(before, tree(scratch));
    }
}
