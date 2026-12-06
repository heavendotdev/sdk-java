package dev.heaven.sdk;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Files in a Computer: {@link Heaven#files()}. They move through
 * {@code /v1/computer/exec} as {@code scp} moves them (docs/API.md, "Running
 * commands in a Computer"), as the user a command runs as, and need what
 * {@code exec} needs: the {@code exec} command and a running Computer.
 *
 * <p>Both directions stream, so a file of any size takes the same memory, and
 * a transfer takes as long as it keeps moving: one that makes no progress for
 * the client's {@code requestTimeout} ends.
 *
 * <pre>{@code
 * heaven.files().upload("blog", "/srv/site.tar", Path.of("site.tar"), 0644);
 * heaven.files().upload("blog", "/etc/app.conf", "port = 8080\n".getBytes(UTF_8));
 * heaven.files().download("blog", "/var/log/app.log", Path.of("app.log"));
 * heaven.files().download("blog", "/var/log/app.log", System.out);
 * }</pre>
 */
public final class ComputerFiles {
    private static final int BLOCK = 64 << 10;
    private static final String EXEC = "/v1/computer/exec";
    private static final SecureRandom RANDOM = new SecureRandom();
    // Ends transfers that stopped moving; one daemon thread for every client.
    private static final ScheduledExecutorService WATCH = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "heaven-transfer-watch");
        t.setDaemon(true);
        return t;
    });

    private final Heaven heaven;

    ComputerFiles(Heaven heaven) {
        this.heaven = heaven;
    }

    /** {@link #upload(String, String, byte[], Integer)}, keeping a file's permissions. */
    public UploadResult upload(String computer, String path, byte[] data) {
        return upload(computer, path, data, null);
    }

    /**
     * Replaces the file at {@code path} in {@code computer} with {@code data}.
     * Heaven writes beside the old file and renames over it once the bytes
     * are whole, so a refused or broken upload leaves the old file as it
     * was. {@code mode} (such as {@code 0644}) sets the permissions; null
     * keeps those of a file already there. An upload whose connection failed
     * is sent again, as a read is: repeating it is harmless.
     */
    public UploadResult upload(String computer, String path, byte[] data, Integer mode) {
        Objects.requireNonNull(data, "data");
        try {
            return send(computer, path, mode, () -> new ByteArrayInputStream(data), true);
        } catch (IOException e) {
            throw new UncheckedIOException(e); // bytes in memory cannot fail to be read
        }
    }

    /** {@link #upload(String, String, Path, Integer)}, keeping a file's permissions. */
    public UploadResult upload(String computer, String path, Path source) throws IOException {
        return upload(computer, path, source, null);
    }

    /**
     * Replaces the file at {@code path} in {@code computer} with the local
     * file {@code source}, read as it is sent, and from its start again if it
     * is sent again. Otherwise as {@link #upload(String, String, byte[], Integer)}.
     *
     * @throws IOException when the local file cannot be read
     */
    public UploadResult upload(String computer, String path, Path source, Integer mode) throws IOException {
        Objects.requireNonNull(source, "source");
        return send(computer, path, mode, () -> Files.newInputStream(source), true);
    }

    /** {@link #upload(String, String, InputStream, Integer)}, keeping a file's permissions. */
    public UploadResult upload(String computer, String path, InputStream source) throws IOException {
        return upload(computer, path, source, null);
    }

    /**
     * Replaces the file at {@code path} in {@code computer} with what
     * {@code source} reads, to its end; it is not closed. A refusal (a missing
     * Computer, a path it may not write) comes before it is read. It is read
     * once, so it is sent again only when it was never read. Its answer lost
     * after it was read to its end is {@code unknown}: read the file to see
     * whether it changed. Broken before then, it is {@code unavailable}, and
     * the file is unchanged.
     *
     * @throws IOException when {@code source} fails, as it failed
     */
    public UploadResult upload(String computer, String path, InputStream source, Integer mode) throws IOException {
        Objects.requireNonNull(source, "source");
        return send(computer, path, mode, () -> source, false);
    }

    /**
     * Writes the file at {@code path} in {@code computer} to {@code out} as
     * it arrives, and answers how many bytes it wrote; {@code out} is not
     * closed. A missing or unreadable file is refused before any byte. A
     * download cut short throws {@link DownloadCutException} after
     * {@code out} has the bytes written before the cut, for the caller to
     * discard. It is sent again only while no byte has arrived.
     *
     * @throws IOException when {@code out} fails, as it failed
     */
    public long download(String computer, String path, OutputStream out) throws IOException {
        Objects.requireNonNull(out, "out");
        return receive(computer, path, out, null);
    }

    /**
     * Writes the file at {@code path} in {@code computer} to the local file
     * {@code target} and answers how many bytes it wrote. It writes beside
     * {@code target} and renames over it only once the file is whole, so a
     * refusal or a download cut short leaves a file already there as it was;
     * one cut short starts over, up to the client's {@code maxRetries}. A
     * replaced file keeps its permissions; a new one gets the umask's.
     *
     * @throws IOException when the local file cannot be written
     */
    public long download(String computer, String path, Path target) throws IOException {
        Objects.requireNonNull(target, "target");
        Path full = target.toAbsolutePath();
        Path part = full.resolveSibling("." + full.getFileName() + "." + HexFormat.of().formatHex(randomTag()) + ".part");
        boolean placed = false;
        try {
            long n;
            try (FileChannel ch = FileChannel.open(part, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                n = receive(computer, path, Channels.newOutputStream(ch), () -> {
                    ch.truncate(0);
                    ch.position(0);
                });
                ch.force(true);
            }
            if (Files.exists(full)) {
                try {
                    Set<PosixFilePermission> kept = Files.getPosixFilePermissions(full);
                    Files.setPosixFilePermissions(part, kept);
                } catch (UnsupportedOperationException notPosix) {
                    // Windows: nothing to keep
                }
            }
            Files.move(part, full, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            placed = true;
            return n;
        } finally {
            if (!placed) Files.deleteIfExists(part);
        }
    }

    private static byte[] randomTag() {
        byte[] tag = new byte[6];
        RANDOM.nextBytes(tag);
        return tag;
    }

    // Uploads.

    interface Opener {
        InputStream open() throws IOException;
    }

    private UploadResult send(String computer, String path, Integer mode, Opener opener, boolean replayable) throws IOException {
        Heaven.Call c = new Heaven.Call("POST", EXEC, query(computer, "upload", path, mode), null, null, null, Heaven.MODE_ONCE);
        for (int attempt = 0; ; attempt++) {
            Source body = new Source(opener, replayable);
            HeavenException err;
            boolean retryable;
            try {
                return sendOnce(c, body);
            } catch (HeavenException e) {
                // Ended first, so a source never read stays unread and can go again.
                boolean read = body.retire();
                err = e;
                if (!e.fromHeaven()) retryable = false; // a redirect, or a proxy's refusal
                else if (e.is(HeavenException.UNKNOWN)) retryable = replayable;
                else retryable = Heaven.NOTHING_CHANGED.contains(e.kind()) && (replayable || !read);
            } catch (Lost e) {
                boolean read = body.retire();
                if (body.failed != null) throw body.failed;
                if (body.whole) {
                    err = lost(HeavenException.UNKNOWN, e.getMessage() + " The upload to " + path + " on " + computer
                            + " was sent whole, so whether the file was replaced is unknown: read it to see, or send it again.", e);
                } else if (read) {
                    err = lost(HeavenException.UNAVAILABLE, e.getMessage() + " The upload to " + path + " on " + computer
                            + " was cut short after " + body.sent + " bytes, so the file is unchanged.", e);
                } else {
                    err = lost(HeavenException.UNAVAILABLE, e.getMessage() + " None of the file was sent, so it is unchanged.", e);
                }
                retryable = !e.stalled && (replayable || !read);
            } finally {
                body.retire();
            }
            if (!retryable || attempt >= heaven.maxRetries || !heaven.waitBeforeRetry(err, attempt)) throw err;
        }
    }

    private UploadResult sendOnce(Heaven.Call c, Source body) throws Lost {
        HttpRequest req = HttpRequest.newBuilder(heaven.httpRequest(c, heaven.uri(c)), (name, value) -> !name.equalsIgnoreCase("Accept-Encoding"))
                .setHeader("Content-Type", "application/octet-stream")
                .expectContinue(true)
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> body))
                .build();
        CompletableFuture<HttpResponse<byte[]>> future = heaven.http.sendAsync(req, HttpResponse.BodyHandlers.ofByteArray());
        Watch watch = new Watch(() -> future.cancel(true));
        body.watch = watch;
        HttpResponse<byte[]> resp;
        try {
            resp = future.get();
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new Lost("Interrupted before the answer arrived.", false);
        } catch (ExecutionException | CancellationException e) {
            throw failed(e, watch);
        } finally {
            watch.stop();
        }
        Map<String, Object> data;
        try {
            data = heaven.answer(resp, c).dataMap();
        } catch (Heaven.Lost e) {
            throw new Lost(e.getMessage(), false);
        }
        return new UploadResult(Fields.str(data, "path"), Fields.number(data, "bytes", 0));
    }

    /**
     * An upload's body: the source as the client reads it, opened at the
     * first read, counting what it read and whether it reached the end, and
     * keeping the source's own failure apart from the connection's.
     */
    private static final class Source extends InputStream {
        private final Opener opener;
        private final boolean owned; // opened here, so closed here; a caller's stream stays open
        private final Object state = new Object();
        private boolean started; // guarded by state
        private boolean retired; // guarded by state
        private volatile InputStream in;
        volatile Watch watch;
        volatile boolean whole;
        volatile long sent;
        volatile IOException failed;

        Source(Opener opener, boolean owned) {
            this.opener = opener;
            this.owned = owned;
        }

        /**
         * Ends this attempt: it reads the source no more. Answers whether it
         * ever did. A read already under way finishes, but it was counted.
         */
        boolean retire() {
            synchronized (state) {
                retired = true;
            }
            try {
                close();
            } catch (IOException ignored) {
                // a stream only read from
            }
            synchronized (state) {
                return started;
            }
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            synchronized (state) {
                if (retired) throw new IOException("This upload attempt has ended.");
                started = true;
            }
            Watch w = watch;
            if (w != null) w.pause(); // the source's pace is not Heaven's
            int n;
            try {
                if (in == null) {
                    in = opener.open();
                    if (retiredNow()) close(); // ended while it opened: nothing is read or left open
                }
                n = in.read(b, off, len);
            } catch (IOException e) {
                if (!retiredNow()) failed = e; // not the source's failure when the attempt closed it
                throw e;
            } finally {
                if (w != null) w.resume();
            }
            if (n < 0) whole = true;
            else sent += n;
            return n;
        }

        private boolean retiredNow() {
            synchronized (state) {
                return retired;
            }
        }

        @Override
        public void close() throws IOException {
            InputStream opened = in;
            if (owned && opened != null) opened.close();
        }
    }

    // Downloads.

    interface Restart {
        void run() throws IOException;
    }

    private long receive(String computer, String path, OutputStream out, Restart restart) throws IOException {
        Heaven.Call c = Heaven.Call.read(EXEC, query(computer, "download", path, null));
        for (int attempt = 0; ; attempt++) {
            long[] written = {0};
            HeavenException err;
            boolean stalled = false;
            try {
                return receiveOnce(c, out, written);
            } catch (HeavenException e) {
                err = e;
            } catch (Lost e) {
                stalled = e.stalled;
                err = written[0] > 0
                        ? new DownloadCutException(e.getMessage() + " The download of " + path + " from " + computer
                                + " was cut short after " + written[0] + " bytes.", written[0], 0, null, e)
                        : lost(HeavenException.UNAVAILABLE, e.getMessage() + " A download changes nothing; send it again.", e);
            }
            // A read changes nothing, so even Heaven's unknown goes again, but
            // not one that stalled, and not over bytes already given out.
            boolean retryable = !stalled && (Heaven.NOTHING_CHANGED.contains(err.kind()) || err.is(HeavenException.UNKNOWN))
                    && (written[0] == 0 || restart != null);
            if (!retryable || attempt >= heaven.maxRetries || !heaven.waitBeforeRetry(err, attempt)) throw err;
            if (written[0] > 0) restart.run();
        }
    }

    private long receiveOnce(Heaven.Call c, OutputStream out, long[] written) throws IOException, Lost {
        HttpRequest req = HttpRequest.newBuilder(heaven.httpRequest(c, heaven.uri(c)), (name, value) -> !name.equalsIgnoreCase("Accept-Encoding")).build();
        CompletableFuture<HttpResponse<InputStream>> future = heaven.http.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream());
        AtomicReference<InputStream> body = new AtomicReference<>();
        Watch watch = new Watch(() -> {
            future.cancel(true);
            InputStream in = body.get();
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // ending it is all that matters
                }
            }
        });
        try {
            HttpResponse<InputStream> resp;
            try {
                resp = future.get();
            } catch (InterruptedException e) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                throw new Lost("Interrupted before the answer arrived.", false);
            } catch (ExecutionException | CancellationException e) {
                throw failed(e, watch);
            }
            try (InputStream in = resp.body()) {
                body.set(in);
                if (resp.statusCode() != 200) {
                    byte[] raw;
                    try {
                        raw = in.readNBytes(1 << 20);
                    } catch (IOException e) {
                        throw new Lost("The answer was cut short: " + e + ".", watch.stalled);
                    }
                    try {
                        heaven.answer(new Heaven.Buffered(resp, raw), c);
                    } catch (Heaven.Lost e) {
                        throw new Lost(e.getMessage(), false);
                    }
                    throw new Lost("HTTP " + resp.statusCode() + " without the file.", false);
                }
                byte[] buf = new byte[BLOCK];
                while (true) {
                    int n;
                    try {
                        n = in.read(buf);
                    } catch (IOException e) {
                        // A chunked answer that ends before its last chunk: the
                        // host stopped. Never taken for the whole file.
                        throw new Lost(watch.stalled ? stallMessage() : "The connection failed: " + e + ".", watch.stalled);
                    }
                    if (watch.stalled) throw new Lost(stallMessage(), true); // a closed stream reads as its end
                    if (n < 0) return written[0];
                    watch.pause(); // the destination's pace is not Heaven's
                    try {
                        out.write(buf, 0, n);
                    } finally {
                        watch.resume();
                    }
                    written[0] += n;
                }
            }
        } finally {
            watch.stop();
        }
    }

    // Both.

    /** The connection failed, stalled, or the answer was not Heaven's. */
    private static final class Lost extends Exception {
        private static final long serialVersionUID = 1L;
        final boolean stalled;

        Lost(String message, boolean stalled) {
            super(message, null, false, false);
            this.stalled = stalled;
        }
    }

    private Lost failed(Exception e, Watch watch) {
        if (watch.stalled) return new Lost(stallMessage(), true);
        Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
        if (cause instanceof HttpConnectTimeoutException || cause instanceof ConnectException) {
            return new Lost("Could not connect to " + heaven.origin() + ": " + cause.getMessage() + ".", false);
        }
        return new Lost("The connection failed: " + cause + ".", false);
    }

    private String stallMessage() {
        return "Heaven made no progress for " + heaven.requestTimeout.toSeconds() + "s.";
    }

    private static HeavenException lost(String kind, String message, Throwable cause) {
        HeavenException e = new HeavenException(ApiError.of(kind, message, null, null), 0, null, false);
        e.initCause(cause);
        return e;
    }

    private static Map<String, Object> query(String computer, String direction, String path, Integer mode) {
        Objects.requireNonNull(computer, "computer");
        Objects.requireNonNull(path, "path");
        if (computer.isEmpty() || path.isEmpty()) throw new IllegalArgumentException("A Computer and a file's path in it, such as /srv/app.tar, are needed.");
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("computer", computer);
        q.put(direction, path);
        if (mode != null) {
            if (mode < 0 || mode > 07777) throw new IllegalArgumentException("mode is a file's permissions, such as 0644, not " + Integer.toOctalString(mode) + ".");
            q.put("mode", String.format("%04o", mode));
        }
        return q;
    }

    /**
     * Ends a transfer that makes no progress for the client's
     * {@code requestTimeout}, while it is not paused.
     */
    private final class Watch {
        private final Runnable end;
        private final ScheduledFuture<?> task;
        private volatile long last = System.nanoTime();
        private volatile boolean paused;
        volatile boolean stalled;

        Watch(Runnable end) {
            this.end = end;
            long limit = heaven.requestTimeout.toNanos();
            long every = Math.max(10, Math.min(1000, heaven.requestTimeout.toMillis() / 4));
            this.task = WATCH.scheduleAtFixedRate(() -> {
                if (!paused && !stalled && System.nanoTime() - last > limit) {
                    stalled = true;
                    end.run();
                }
            }, every, every, TimeUnit.MILLISECONDS);
        }

        void pause() {
            paused = true;
        }

        void resume() {
            last = System.nanoTime();
            paused = false;
        }

        void stop() {
            task.cancel(false);
        }
    }
}
