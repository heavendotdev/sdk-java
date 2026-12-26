package dev.heaven.sdk;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.NotLinkException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Copies a file or folder as one gzip-compressed tar stream, in the same form
 * as the hvn CLI and the sandbox. It keeps links, permissions and times.
 *
 * <p>Whatever a stream or the links in the local folder say, nothing is
 * written outside the folder that the caller named. A stream is read to its
 * end and checked before anything changes. Every parent in it is a folder of
 * its own, links are written last, and no link in the local folder is
 * followed.
 */
final class FolderCopy {
    /** Every chunk of a stream but the last has this size. */
    static final int CHUNK = 512 * 1024;
    /** How many chunks are on their way at once. */
    static final int AT_ONCE = 4;
    /** Files up to this size are read before they are sent, so one that changes meanwhile is read again. */
    private static final long SMALL = 1024 * 1024;
    /** The longest array that every JVM can make. */
    private static final int MAX_ARRAY = Integer.MAX_VALUE - 8;
    private static final boolean WINDOWS = java.io.File.separatorChar == '\\';

    static final String BAD_NAME = "has a name that this copy cannot carry";
    static final String INVALID = "is not valid in a folder copy";
    static final String IS_FOLDER = "is a folder";
    private static final String NOT_EMPTY = "is a folder with files in it, where the copy has a file or a link";
    private static final String MOVED = "was replaced by another program during the copy";
    private static final String SHRUNK = "became shorter while it was read. Copy it again once nothing writes to it";

    /** Windows gives some names another meaning, such as con, a:b or a dot at the end. */
    private static final Pattern WINDOWS_NAME = Pattern.compile(
            "[\\\\:<>\"|?*\\x00-\\x1f]|[. ]\\z|^(con|prn|aux|nul|conin\\$|conout\\$|(com|lpt)[0-9\\u00b9\\u00b2\\u00b3])\\s*(\\.|\\z)",
            Pattern.CASE_INSENSITIVE);

    private FolderCopy() {}

    static HeavenException refuse(String name, String why) {
        return new HeavenException("file_refused", name + " " + why + ".", null, Map.of(), null);
    }

    // ---- The copy

    static SandboxCopy upload(Heaven client, String sandbox, Path local, String remote) {
        Objects.requireNonNull(remote, "remote");
        look(local, true, false);
        var packer = new Packer();
        send(client, sandbox, remote, tar -> {
            packer.pack(local, tar);
            return packer.files;
        });
        return new SandboxCopy(packer.files, packer.skipped, packer.changed);
    }

    /** Put one file from memory in place. Only root can read it, as with a write of a single request. */
    static void write(Heaven client, String sandbox, String remote, byte[] data) {
        send(client, sandbox, remote, tar -> {
            tar.write(Tar.header(new Tar.Entry(".", Tar.Kind.FILE, 0600, Instant.now(), data.length, "")));
            tar.write(data);
            Tar.pad(tar, data.length);
            return 1;
        });
    }

    /** Writes the entries of a stream, and answers how many files and links they are. */
    private interface Source {
        long writeTo(OutputStream tar) throws IOException;
    }

    /** Send what {@code source} writes, and have the sandbox put it in place. */
    private static void send(Heaven client, String sandbox, String remote, Source source) {
        var copy = new Copy(client, sandbox, "unpack", remote);
        ExecutorService pool = pool();
        try {
            copy.start();
            var chunks = new Chunks(copy, pool);
            long files;
            var gzip = gzip(chunks);
            try {
                var tar = new BufferedOutputStream(gzip, 64 * 1024);
                files = source.writeTo(tar);
                Tar.end(tar);
                tar.flush();
                gzip.finish();
            } catch (IOException e) {
                throw local(e);
            } finally {
                chunks.stop();
                quietly(gzip);
            }
            long written = number(copy.commit(chunks.finish()), "files");
            if (written != files) {
                throw refuse("The copy", "is not complete: the sandbox wrote " + written + " of " + files + " files");
            }
        } catch (RuntimeException | Error e) {
            copy.abort(pool);
            throw e;
        } finally {
            pool.shutdownNow();
        }
    }

    static SandboxCopy download(Heaven client, String sandbox, String remote, Path local) {
        Objects.requireNonNull(remote, "remote");
        Path target = local.toAbsolutePath().normalize();
        Path parent = target.getParent() == null ? target : target.getParent();
        // The whole stream waits beside the target, so a copy that fails changes nothing.
        Path staged = parent.resolve(".heaven-" + UUID.randomUUID() + ".part");
        var copy = new Copy(client, sandbox, "pack", remote);
        ExecutorService pool = pool();
        try {
            copy.start();
            var stream = new Arriving(copy, pool);
            try {
                Files.createDirectories(parent);
                try (var part = new BufferedOutputStream(Channels.newOutputStream(create(staged)), 64 * 1024)) {
                    stream.transferTo(part);
                }
            } catch (IOException e) {
                throw local(e);
            }
            var reply = copy.commit(stream.finish());
            check(staged, target, number(reply, "files"));
            if (Thread.currentThread().isInterrupted()) throw Heaven.interrupted(null);
            var unpacker = new Unpacker();
            // Once it begins, the copy is written whole, also when the thread is interrupted.
            uninterruptibly(() -> unpacker.unpack(staged, target));
            var skipped = new ArrayList<>(unpacker.skipped);
            skipped.addAll(strings(reply, "skipped"));
            return new SandboxCopy(unpacker.files, skipped, strings(reply, "changed"));
        } catch (RuntimeException | Error e) {
            copy.abort(pool);
            throw e;
        } finally {
            pool.shutdownNow();
            try {
                Files.deleteIfExists(staged);
            } catch (IOException ignored) {
                // It has a name of its own beside the target.
            }
        }
    }

    /** Read one file into memory. Nothing of it is returned before the sandbox has confirmed all of it. */
    static byte[] read(Heaven client, String sandbox, String remote, HeavenException refusal) {
        var copy = new Copy(client, sandbox, "pack", remote);
        ExecutorService pool = pool();
        try {
            copy.start();
            var stream = new Arriving(copy, pool);
            byte[] data;
            try (var tar = open(stream)) {
                var file = tar.next();
                if (file == null) throw refuse("The copy", "is not complete");
                new Names().add(file);
                if (file.kind() == Tar.Kind.FOLDER) throw refuse(remote, IS_FOLDER);
                if (file.size() > MAX_ARRAY) throw refuse(remote, "is too large to read into memory. Copy it with copyToLocal");
                // This takes memory only for what arrives, whatever size the stream says.
                data = tar.content().readNBytes((int) file.size());
                if (tar.next() != null) throw refuse(remote, INVALID);
                stream.transferTo(OutputStream.nullOutputStream());
            } catch (IOException e) {
                throw damaged(e);
            }
            var reply = copy.commit(stream.finish());
            if (number(reply, "files") != 1) throw refuse("The copy", "is not complete");
            // A virtual file can report size zero and yield just the first byte in a copy.
            if (data.length <= SandboxFs.ONE_REQUEST && !strings(reply, "changed").isEmpty()) throw refusal;
            return data;
        } catch (RuntimeException | Error e) {
            copy.abort(pool);
            throw e;
        } finally {
            pool.shutdownNow();
        }
    }

    record Received(byte[] data, boolean more) {}

    /**
     * One copy, which the sandbox knows by its ID. It knows a repeated step
     * by its offset, so a lost answer does no harm.
     */
    private static final class Copy {
        private final Heaven client;
        private final String sandbox;
        private final Map<String, Object> transfer = new LinkedHashMap<>();
        private volatile String run;
        private volatile boolean stopped;
        /** Whether the sandbox said that it is putting an upload in place. */
        private volatile boolean placing;

        Copy(Heaven client, String sandbox, String direction, String remote) {
            this.client = client;
            this.sandbox = sandbox;
            transfer.put("id", UUID.randomUUID().toString());
            transfer.put("direction", direction);
            transfer.put("path", remote);
        }

        private Map<String, Object> step(String step, byte[] data, Map<String, Object> fields, Sandboxes.Wait limit) {
            var about = new LinkedHashMap<>(transfer);
            about.put("step", step);
            about.putAll(fields);
            var call = new Heaven.Call(Contract.transferRequest(sandbox, about, Fields.of("run", run, "data", data)));
            call.wait = limit;
            // Nothing changes until the sandbox puts an upload in place.
            call.changes = step.equals("commit") && "unpack".equals(transfer.get("direction"));
            call.repeat = "The files may or may not be in place. Look at them in the sandbox before copying them again.";
            if (placing) call.lost();
            if (limit == null) {
                // Only abort goes out once the copy has stopped. An interrupted
                // thread sends nothing, so a step it began is not left in flight.
                if (stopped) throw refuse("The copy", "was stopped");
                if (Thread.currentThread().isInterrupted()) throw call.mark(Heaven.interrupted(call.doubt()));
            }
            // Once the sandbox knows the copy, its steps outlast a lost connection.
            if (run != null) call.reconnect = Heaven.RECONNECT;
            var reply = Fields.map(client.send(call));
            String known = Fields.str(reply, "run");
            if (known != null) run = known;
            return reply;
        }

        void start() {
            step("start", null, Map.of(), null);
        }

        void send(long offset, byte[] data) {
            step("chunk", data, Map.of("offset", offset), null);
        }

        /** The chunk at an offset, and whether more follows. */
        Received receive(long offset) {
            while (true) {
                var reply = step("chunk", null, Map.of("offset", offset), null);
                String data = Fields.str(reply, "data");
                boolean growing = Boolean.TRUE.equals(reply.get("growing"));
                // Nothing yet means that the sandbox still reads its files.
                if (data != null && !data.isEmpty() || !growing) {
                    return new Received(data == null ? new byte[0] : Base64.getDecoder().decode(data), growing);
                }
            }
        }

        /** Have the sandbox check the stream and, for an upload, put it in place. */
        Map<String, Object> commit(String digest) {
            while (true) {
                var reply = step("commit", null, Map.of("digest", digest), null);
                if (!Boolean.TRUE.equals(reply.get("growing"))) return reply;
                placing = "unpack".equals(transfer.get("direction"));
            }
        }

        /**
         * End what is under way, and let the sandbox forget the copy. Also when
         * the thread was interrupted. The steps on {@code pool} end first, so
         * the copy begins nothing once the sandbox has been told to forget it.
         */
        void abort(ExecutorService pool) {
            stopped = true;
            pool.shutdownNow();
            boolean interrupted = Thread.interrupted();
            try {
                // An interrupted step ends at once: it waits for no answer.
                if (!pool.awaitTermination(5, TimeUnit.SECONDS)) return;
                if (run == null) return;
                var limit = client.sandboxes().new Wait(Duration.ofSeconds(5),
                        () -> new HeavenException("timeout", "The copy could not be stopped in time.", null, Map.of(), null));
                step("abort", null, Map.of(), limit);
            } catch (InterruptedException e) {
                interrupted = true;
            } catch (RuntimeException ignored) {
                // The sandbox forgets an unfinished copy by itself.
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    /** Takes the stream and sends it in chunks, a few at once. */
    private static final class Chunks extends OutputStream {
        private final Copy copy;
        private final ExecutorService pool;
        private final Deque<Future<?>> sending = new ArrayDeque<>();
        private final MessageDigest sum = sha256();
        private byte[] part = new byte[CHUNK];
        private int size;
        private long offset;
        private boolean stopped;

        Chunks(Copy copy, ExecutorService pool) {
            this.copy = copy;
            this.pool = pool;
        }

        @Override
        public void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            if (stopped) return;
            sum.update(b, off, len);
            while (len > 0) {
                int n = Math.min(len, CHUNK - size);
                System.arraycopy(b, off, part, size, n);
                size += n;
                off += n;
                len -= n;
                if (size == CHUNK) {
                    send(part);
                    part = new byte[CHUNK];
                    size = 0;
                }
            }
        }

        private void send(byte[] chunk) {
            while (sending.size() >= AT_ONCE) result(sending.poll());
            long at = offset;
            sending.add(pool.submit(() -> copy.send(at, chunk)));
            offset += chunk.length;
        }

        /** Nothing more is sent, whatever is written. */
        void stop() {
            stopped = true;
        }

        /** Send the rest, wait until all of it has arrived, and return the stream's SHA-256 digest. */
        String finish() {
            if (size > 0) send(java.util.Arrays.copyOf(part, size));
            size = 0;
            while (!sending.isEmpty()) result(sending.poll());
            return HexFormat.of().formatHex(sum.digest());
        }
    }

    /** The stream of a download in its order, with a few chunks on their way at once. */
    private static final class Arriving extends InputStream {
        private final Copy copy;
        private final ExecutorService pool;
        private final Deque<Future<Received>> asked = new ArrayDeque<>();
        private final MessageDigest sum = sha256();
        private long offset;
        private byte[] chunk = new byte[0];
        private int at;
        private boolean more = true;

        Arriving(Copy copy, ExecutorService pool) {
            this.copy = copy;
            this.pool = pool;
        }

        @Override
        public int read() {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (len == 0) return 0;
            while (at == chunk.length) {
                if (!more) return -1;
                next();
            }
            int n = Math.min(len, chunk.length - at);
            System.arraycopy(chunk, at, b, off, n);
            at += n;
            return n;
        }

        private void next() {
            while (asked.size() < AT_ONCE) {
                long from = offset;
                asked.add(pool.submit(() -> copy.receive(from)));
                offset += CHUNK;
            }
            Received got = result(asked.poll());
            sum.update(got.data);
            chunk = got.data;
            at = 0;
            more = got.more;
        }

        /** Wait for the chunks that were asked for past the end, and return the stream's SHA-256 digest. */
        String finish() {
            for (var late : asked) {
                try {
                    result(late);
                } catch (HeavenException e) {
                    if ("interrupted".equals(e.code())) throw e;
                }
            }
            return HexFormat.of().formatHex(sum.digest());
        }
    }

    // ---- Reading a local file or folder

    /** Writes the tar stream of a file or folder. It never follows a link inside the folder. */
    private static final class Packer {
        long files;
        final List<String> skipped = new ArrayList<>();
        final List<String> changed = new ArrayList<>();
        private OutputStream tar;

        void pack(Path source, OutputStream tar) throws IOException {
            this.tar = tar;
            var found = look(source, true, false);
            if (found.isDirectory()) folder(".", source, found);
            else if (found.isRegularFile()) file(".", source, found);
            else throw refuse(source.toString(), "is not a file or a folder");
        }

        private void add(String name, Tar.Kind kind, BasicFileAttributes found, long size, String target) throws IOException {
            Instant mtime = found.lastModifiedTime().toInstant().truncatedTo(ChronoUnit.MICROS);
            tar.write(Tar.header(new Tar.Entry(name, kind, mode(found) & (WINDOWS ? 0755 : 0777), mtime, size, target)));
        }

        private void folder(String name, Path path, BasicFileAttributes found) throws IOException {
            add(name, Tar.Kind.FOLDER, found, 0, "");
            List<String> names = new ArrayList<>();
            try (DirectoryStream<Path> list = Files.newDirectoryStream(path)) {
                for (Path child : list) names.add(child.getFileName().toString());
            } catch (NoSuchFileException | NotDirectoryException e) {
                return; // it went away
            }
            // The list must be of the folder that was found, not of what a link put in its place.
            var now = look(path, name.equals("."), true);
            if (now == null || !Objects.equals(key(now, path), key(found, path))) {
                changed.add(name);
                return;
            }
            Collections.sort(names);
            for (String base : names) {
                String child = name.equals(".") ? base : name + "/" + base;
                // A name that is not UTF-8 arrives with a replacement character, and leads nowhere.
                if (base.indexOf('\ufffd') >= 0 || WINDOWS && WINDOWS_NAME.matcher(base).find()) throw refuse(child, BAD_NAME);
                Path below = path.resolve(base);
                var at = look(below, false, true);
                if (at == null) continue;
                if (isFolder(at)) {
                    folder(child, below, at);
                } else if (at.isRegularFile()) {
                    file(child, below, at);
                } else if (at.isSymbolicLink()) {
                    String target;
                    try {
                        target = Files.readSymbolicLink(below).toString();
                    } catch (NoSuchFileException | NotLinkException e) {
                        continue;
                    }
                    if (target.indexOf('\ufffd') >= 0) throw refuse(child, BAD_NAME);
                    add(child, Tar.Kind.LINK, at, 0, target);
                    files++;
                } else {
                    skipped.add(child);
                }
            }
        }

        private void file(String name, Path path, BasicFileAttributes listed) throws IOException {
            boolean top = name.equals(".");
            Set<OpenOption> options = top ? Set.of(StandardOpenOption.READ) : Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
            SeekableByteChannel file;
            try {
                file = Files.newByteChannel(path, options);
            } catch (NoSuchFileException e) {
                return;
            } catch (FileSystemException e) {
                var now = look(path, top, true);
                if (!top && (now == null || !now.isRegularFile())) {
                    changed.add(name); // a link took its place
                    return;
                }
                throw e;
            }
            boolean same;
            try (file) {
                var found = look(path, top, true);
                if (!top && (found == null || !found.isRegularFile() || !Objects.equals(found.fileKey(), listed.fileKey()))) {
                    changed.add(name);
                    return;
                }
                if (found == null) found = listed;
                if (found.size() <= SMALL) {
                    byte[] data = new byte[0];
                    same = false;
                    for (int attempt = 0; attempt < 3 && !same; attempt++) {
                        var before = found;
                        file.position(0);
                        data = readUpTo(file, (int) before.size() + 1);
                        var now = look(path, top, true);
                        if (now != null) found = now;
                        same = now != null && unchanged(before, now) && data.length == before.size();
                    }
                    add(name, Tar.Kind.FILE, found, data.length, "");
                    tar.write(data);
                    Tar.pad(tar, data.length);
                } else {
                    long size = found.size();
                    add(name, Tar.Kind.FILE, found, size, "");
                    var buffer = ByteBuffer.allocate(256 * 1024);
                    for (long at = 0; at < size; ) {
                        buffer.clear().limit((int) Math.min(buffer.capacity(), size - at));
                        int n = file.read(buffer);
                        if (n < 0) throw refuse(name, SHRUNK);
                        tar.write(buffer.array(), 0, n);
                        at += n;
                    }
                    Tar.pad(tar, size);
                    var now = look(path, top, true);
                    same = now != null && unchanged(found, now);
                }
            }
            files++;
            if (!same) changed.add(name);
        }
    }

    private static boolean unchanged(BasicFileAttributes before, BasicFileAttributes now) {
        return before.size() == now.size() && before.lastModifiedTime().equals(now.lastModifiedTime());
    }

    private static byte[] readUpTo(SeekableByteChannel file, int size) throws IOException {
        var buffer = ByteBuffer.allocate(size);
        while (buffer.hasRemaining() && file.read(buffer) >= 0) {
            // Read until the end or until it is full.
        }
        return java.util.Arrays.copyOf(buffer.array(), buffer.position());
    }

    // ---- Writing a local file or folder

    private static Tar.Reader open(Path staged) throws IOException {
        return open(Files.newInputStream(staged));
    }

    private static Tar.Reader open(InputStream stream) throws IOException {
        return new Tar.Reader(new BufferedInputStream(new GZIPInputStream(stream, 64 * 1024), 64 * 1024));
    }

    /** A stream that ended early or is not gzip is refused. Any other error is this computer's. */
    private static RuntimeException damaged(IOException e) {
        if (e instanceof EOFException || e instanceof java.util.zip.ZipException) {
            var refused = refuse("The copy", "is damaged");
            refused.initCause(e);
            return refused;
        }
        return local(e);
    }

    /**
     * Read the whole stream, with its number of files, and compare it with
     * what is at {@code target}, so that a copy which cannot work changes
     * nothing.
     */
    static void check(Path staged, Path target, long files) {
        var names = new Names();
        Set<String> real = new HashSet<>(); // folders of the stream that are there already
        try (var tar = open(staged)) {
            for (Tar.Entry e; (e = tar.next()) != null; ) {
                String name = names.add(e);
                if (e.kind() != Tar.Kind.FOLDER) files--;
                if (name.equals(".")) {
                    if (Files.exists(target)) {
                        boolean folder = e.kind() == Tar.Kind.FOLDER;
                        if (folder ? !Files.isDirectory(target) : !Files.isRegularFile(target)) {
                            throw refuse(target.toString(), folder ? "is not a folder" : "is not a file");
                        }
                        if (folder) real.add(".");
                    }
                    continue;
                }
                Path path = target.resolve(name);
                if (!real.contains(parent(name)) || !isFolder(look(path, false, true))) continue;
                if (e.kind() == Tar.Kind.FOLDER) {
                    real.add(name);
                } else {
                    try (var list = Files.newDirectoryStream(path)) {
                        if (list.iterator().hasNext()) throw refuse(name, NOT_EMPTY);
                    }
                }
            }
        } catch (IOException e) {
            throw damaged(e);
        }
        if (files != 0) throw refuse("The copy", "is not complete");
    }

    /** What a stream may say, whoever made it: each name once, and only below a folder of the same stream. */
    static final class Names {
        private final Map<String, Boolean> folder = new HashMap<>();

        String add(Tar.Entry e) {
            boolean first = folder.isEmpty();
            String name = e.name();
            boolean fits = first ? name.equals(".") && e.kind() != Tar.Kind.LINK
                    : !name.equals(".") && !folder.containsKey(name) && Boolean.TRUE.equals(folder.get(parent(name)));
            boolean sound = e.size() >= 0 && !e.sparse() && Math.abs(e.mtime().getEpochSecond()) < 1L << 40;
            if (!fits || !sound || e.kind() == Tar.Kind.LINK && (e.target().isEmpty() || e.size() != 0)) throw refuse(name, INVALID);
            if (!first) {
                for (String part : name.split("/", -1)) {
                    if (part.isEmpty() || part.equals(".") || part.equals("..") || part.indexOf('\0') >= 0
                            || WINDOWS && WINDOWS_NAME.matcher(part).find()) {
                        throw refuse(name, BAD_NAME);
                    }
                }
            }
            folder.put(name, e.kind() == Tar.Kind.FOLDER);
            return name;
        }
    }

    static String parent(String name) {
        int slash = name.lastIndexOf('/');
        return slash < 0 ? "." : name.substring(0, slash);
    }

    /** Writes a stream that {@link #check} has accepted. Each file takes its name only once it is complete. */
    private static final class Unpacker {
        private Path root;
        /**
         * The folders of this copy, by their identity on the disk. Not every
         * system can open a file below an open folder. So before and after
         * something is made in a folder, its path must still lead to that
         * same folder.
         */
        private final Map<String, Object> known = new HashMap<>();
        /** The names that were written, by what they have in common, and the names that were left out. */
        private final Map<String, List<String>> written = new HashMap<>();
        private final Set<String> left = new HashSet<>();
        long files;
        final List<String> skipped = new ArrayList<>();

        void unpack(Path staged, Path target) {
            var names = new Names();
            List<Tar.Entry> folders = new ArrayList<>();
            List<Tar.Entry> links = new ArrayList<>();
            try (var tar = open(staged)) {
                for (Tar.Entry e; (e = tar.next()) != null; ) {
                    String name = names.add(e);
                    if (name.equals(".")) {
                        boolean made = e.kind() == Tar.Kind.FOLDER && !Files.isDirectory(target);
                        if (made) {
                            mkdir(target);
                            folders.add(e);
                        }
                        // The name can be a link to the file, as for any other program.
                        Path real = real(target);
                        root = e.kind() == Tar.Kind.FOLDER ? real : real.getParent();
                        known.put(".", identity("."));
                        if (e.kind() == Tar.Kind.FILE) file(real.getFileName().toString(), e, tar);
                    } else if (left.contains(parent(name)) || e.kind() != Tar.Kind.LINK && taken(name)
                            && !(e.kind() == Tar.Kind.FOLDER && isFolder(look(at(name), false, true)))) {
                        leave(name); // but two folders become one
                    } else if (e.kind() == Tar.Kind.FOLDER) {
                        folder(name);
                        folders.add(e);
                    } else if (e.kind() == Tar.Kind.LINK) {
                        links.add(e);
                    } else {
                        file(name, e, tar);
                    }
                }
            } catch (IOException e) {
                throw damaged(e);
            }
            try {
                // Links come last, so nothing in the stream is ever written through one.
                for (var e : links) {
                    if (taken(e.name())) leave(e.name());
                    else link(e.name(), e.target());
                }
                // Folders get their own mode and time after everything inside them.
                Collections.reverse(folders);
                for (var e : folders) {
                    still(e.name());
                    dress(at(e.name()), e);
                }
            } catch (IOException e) {
                throw local(e);
            }
        }

        private Path at(String name) {
            return name.equals(".") ? root : root.resolve(name);
        }

        private Object identity(String name) throws IOException {
            var found = look(at(name), false, true);
            return found != null && isFolder(found) ? key(found, at(name)) : null;
        }

        /**
         * Whether an earlier name of the stream has the place of this one.
         * macOS and Windows give README and readme one place, and macOS both
         * ways to write an accent. The disk decides about names that are alike.
         */
        private boolean taken(String name) throws IOException {
            String small = Normalizer.normalize(name, Normalizer.Form.NFD).toLowerCase(Locale.ROOT);
            String alike = Normalizer.normalize(small.toUpperCase(Locale.ROOT), Normalizer.Form.NFD);
            var earlier = written.computeIfAbsent(alike, key -> new ArrayList<>());
            for (String other : earlier) {
                if (samePlace(at(other), at(name))) return true;
            }
            earlier.add(name);
            return false;
        }

        /** Write nothing under this name. What is below a folder that is left goes with it and is not named. */
        private void leave(String name) {
            if (!left.contains(parent(name))) skipped.add(name);
            left.add(name);
        }

        private void still(String name) throws IOException {
            Object was = known.get(name);
            if (was == null || !was.equals(identity(name))) throw refuse(at(name).toString(), MOVED);
        }

        private void folder(String name) throws IOException {
            still(parent(name));
            Path path = at(name);
            var found = look(path, false, true);
            if (found != null && !isFolder(found)) {
                Files.delete(path);
                found = null;
            }
            if (found == null) {
                mkdir(path);
            } else if ((mode(found) & 0700) != 0700 && found instanceof PosixFileAttributes) {
                Files.setPosixFilePermissions(path, permissions(mode(found) | 0700));
            }
            known.put(name, identity(name));
        }

        /** Make what takes the name {@code name} beside it, then put it in place. */
        private void temporary(String name, Make make) throws IOException {
            Path made = at(parent(name)).resolve(".heaven-" + UUID.randomUUID());
            still(parent(name));
            try {
                make.at(made);
                still(parent(name));
                Path path = at(name);
                if (isFolder(look(path, false, true))) {
                    try {
                        Files.delete(path); // only an empty one goes
                    } catch (IOException e) {
                        throw refuse(name, NOT_EMPTY);
                    }
                }
                Files.move(made, path, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException | RuntimeException | Error e) {
                try {
                    Files.deleteIfExists(made);
                } catch (IOException ignored) {
                    // The first error says what happened.
                }
                throw e;
            }
            files++;
        }

        private void file(String name, Tar.Entry e, Tar.Reader tar) throws IOException {
            temporary(name, made -> {
                try (var out = create(made)) {
                    var there = look(made, false, true);
                    if (there == null || !there.isRegularFile()) throw refuse(at(name).toString(), MOVED);
                    still(parent(name));
                    InputStream content = tar.content();
                    byte[] buffer = new byte[256 * 1024];
                    for (int n; (n = content.read(buffer)) >= 0; ) {
                        var piece = ByteBuffer.wrap(buffer, 0, n);
                        while (piece.hasRemaining()) out.write(piece);
                    }
                }
                dress(made, e);
            });
        }

        private void link(String name, String target) throws IOException {
            Path to;
            try {
                to = Path.of(target);
            } catch (InvalidPathException e) {
                throw refuse(name, BAD_NAME);
            }
            try {
                temporary(name, made -> {
                    try {
                        Files.createSymbolicLink(made, to);
                    } catch (IOException | UnsupportedOperationException e) {
                        if (!WINDOWS) throw e;
                        throw new NoLinks();
                    }
                });
            } catch (NoLinks e) {
                skipped.add(name); // Windows lets few accounts make one
            }
        }
    }

    private interface Make {
        void at(Path made) throws IOException;
    }

    private static final class NoLinks extends RuntimeException {
        private static final long serialVersionUID = 1L;

        NoLinks() {
            super(null, null, false, false);
        }
    }

    /** Give a file or folder its mode and time. */
    private static void dress(Path path, Tar.Entry e) throws IOException {
        var posix = Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null) posix.setPermissions(permissions(e.mode() & 0777));
        Files.getFileAttributeView(path, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                .setTimes(FileTime.from(settable(e.mtime())), null, null);
    }

    /**
     * The JDK cannot set a time before 1970 with a fraction of a second: it
     * sets 1970 instead. Such a time keeps its whole second.
     */
    static Instant settable(Instant t) {
        return t.getEpochSecond() < 0 ? t.truncatedTo(ChronoUnit.SECONDS) : t;
    }

    /** The path of {@code target}, with any links in it followed as far as they lead. */
    private static Path real(Path target) throws IOException {
        Path path = target;
        for (int hops = 0; hops < 40; hops++) {
            if (Files.exists(path)) return path.toRealPath();
            if (!Files.isSymbolicLink(path)) break;
            path = path.resolveSibling(Files.readSymbolicLink(path)).normalize();
        }
        return path.getParent().toRealPath().resolve(path.getFileName());
    }

    // ---- Files on this computer

    /** What is at a path, or null. {@code follow} follows a link there; {@code missing} allows nothing to be there. */
    private static BasicFileAttributes look(Path path, boolean follow, boolean missing) {
        LinkOption[] options = follow ? new LinkOption[0] : new LinkOption[] {LinkOption.NOFOLLOW_LINKS};
        Class<? extends BasicFileAttributes> kind = WINDOWS ? DosFileAttributes.class : PosixFileAttributes.class;
        try {
            return Files.readAttributes(path, kind, options);
        } catch (NoSuchFileException | NotDirectoryException e) {
            if (missing) return null;
            throw local(e);
        } catch (UnsupportedOperationException e) {
            try {
                return Files.readAttributes(path, BasicFileAttributes.class, options);
            } catch (NoSuchFileException | NotDirectoryException gone) {
                if (missing) return null;
                throw local(gone);
            } catch (IOException other) {
                throw local(other);
            }
        } catch (FileSystemException e) {
            // A file where the path needs a folder.
            if (missing && e.getReason() != null && e.getReason().toLowerCase(Locale.ROOT).contains("not a directory")) return null;
            throw local(e);
        } catch (IOException e) {
            throw local(e);
        }
    }

    /** A real folder. A junction on Windows is a link that calls itself one. */
    private static boolean isFolder(BasicFileAttributes found) {
        return found != null && found.isDirectory() && !found.isOther() && !found.isSymbolicLink();
    }

    /** What tells one folder from another, where its path can lead somewhere else later. */
    private static Object key(BasicFileAttributes found, Path path) {
        Object key = found.fileKey();
        return key != null ? key : path.toAbsolutePath() + " " + found.creationTime();
    }

    /** Whether two paths lead to one file, folder or link. A link is not followed. */
    private static boolean samePlace(Path a, Path b) throws IOException {
        var one = look(a, false, true);
        var two = look(b, false, true);
        if (one == null || two == null) return false;
        if (one.fileKey() != null) return one.fileKey().equals(two.fileKey());
        // Windows has no key, but knows the name that was written. Its paths are equal whatever their case, so compare the text.
        return a.toRealPath(LinkOption.NOFOLLOW_LINKS).toString().equals(b.toRealPath(LinkOption.NOFOLLOW_LINKS).toString());
    }

    private static int mode(BasicFileAttributes found) {
        if (found instanceof PosixFileAttributes posix) {
            int mode = 0;
            for (PosixFilePermission p : posix.permissions()) mode |= 1 << (8 - p.ordinal());
            return mode;
        }
        boolean readOnly = found instanceof DosFileAttributes dos && dos.isReadOnly();
        return found.isDirectory() ? 0755 : readOnly ? 0444 : 0644;
    }

    private static Set<PosixFilePermission> permissions(int mode) {
        Set<PosixFilePermission> out = EnumSet.noneOf(PosixFilePermission.class);
        for (PosixFilePermission p : PosixFilePermission.values()) {
            if ((mode & 1 << (8 - p.ordinal())) != 0) out.add(p);
        }
        return out;
    }

    private static boolean posix() {
        return !WINDOWS;
    }

    /** A new file that only its owner can read, made where nothing was. */
    private static SeekableByteChannel create(Path path) throws IOException {
        Set<OpenOption> options = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        if (!posix()) return Files.newByteChannel(path, options);
        FileAttribute<?> owner = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        return Files.newByteChannel(path, options, owner);
    }

    private static void mkdir(Path path) throws IOException {
        if (posix()) Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        else Files.createDirectory(path);
    }

    // ---- Helpers

    private static ExecutorService pool() {
        return Executors.newFixedThreadPool(AT_ONCE, work -> {
            var thread = new Thread(work, "heaven-copy");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** The result of work on another thread, with its own exception. */
    private static <T> T result(Future<T> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            throw Heaven.interrupted(null);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException r) throw r;
            if (e.getCause() instanceof Error err) throw err;
            throw new IllegalStateException(e.getCause());
        }
    }

    /** Run {@code work} to its end on its own thread. An interrupt waits until it is done. */
    private static void uninterruptibly(Runnable work) {
        var task = new FutureTask<Void>(work, null);
        var thread = new Thread(task, "heaven-unpack");
        thread.start();
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    task.get();
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof RuntimeException r) throw r;
                    if (e.getCause() instanceof Error err) throw err;
                    throw new IllegalStateException(e.getCause());
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** An error of this computer's. An interrupt that closed a file ends the copy as any interrupt does. */
    private static RuntimeException local(IOException e) {
        if (e instanceof ClosedByInterruptException) {
            var error = Heaven.interrupted(null);
            error.initCause(e);
            return error;
        }
        return new UncheckedIOException(e);
    }

    /** Gzip at its fastest level, as the CLI writes it. */
    private static GZIPOutputStream gzip(OutputStream out) {
        try {
            return new GZIPOutputStream(out, 64 * 1024) {
                {
                    def.setLevel(1);
                }
            };
        } catch (IOException e) {
            throw local(e);
        }
    }

    private static void quietly(OutputStream out) {
        try {
            out.close();
        } catch (IOException | RuntimeException ignored) {
            // Nothing more is sent.
        }
    }

    private static long number(Map<String, Object> reply, String name) {
        Long n = Fields.longOrNull(reply, name);
        return n == null ? 0 : n;
    }

    private static List<String> strings(Map<String, Object> reply, String name) {
        return Fields.list(reply, name).stream().filter(String.class::isInstance).map(String.class::cast).toList();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
