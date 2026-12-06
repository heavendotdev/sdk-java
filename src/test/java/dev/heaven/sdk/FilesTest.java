package dev.heaven.sdk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Uploads and downloads against a loopback stand-in that moves files as the
 * lobby's /v1/computer/exec does (internal/lobby/remote_files.go): an upload
 * is the chunked request body, refused before {@code 100 Continue} when the
 * Computer or path is wrong, and answered {path, bytes} once whole; a
 * download is the file's bytes, chunked, and one the host cut short ends
 * without its last chunk, never as a whole file.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class FilesTest {
    /** Every byte value, 75 KiB. */
    static final byte[] BINARY = new byte[256 * 300];

    static {
        for (int i = 0; i < BINARY.length; i++) BINARY[i] = (byte) i;
    }

    @TempDir
    Path dir;
    FileLobby lobby;
    Heaven heaven;
    final List<Duration> slept = new ArrayList<>();

    @BeforeEach
    void start() throws IOException {
        lobby = new FileLobby();
        heaven = client(Duration.ofSeconds(20));
    }

    Heaven client(Duration timeout) {
        Heaven h = Heaven.builder().apiKey("heaven1.test").baseUrl(lobby.url()).requestTimeout(timeout).build();
        h.sleeper = slept::add;
        return h;
    }

    @AfterEach
    void stop() throws IOException {
        lobby.close();
    }

    @Test
    void binaryAndEmptyFilesGoUpAndComeBackWhole() throws IOException {
        UploadResult up = heaven.files().upload("my-site", "/srv/blob", BINARY, 0640);
        assertEquals(new UploadResult("/srv/blob", BINARY.length), up);
        FileLobby.Seen seen = lobby.seen.get(0);
        assertEquals(Map.of("computer", "my-site", "upload", "/srv/blob", "mode", "0640"), seen.query());
        assertEquals("application/octet-stream", seen.headers().get("content-type"));
        assertEquals("Bearer heaven1.test", seen.headers().get("authorization"));
        assertFalse(seen.headers().containsKey("idempotency-key"));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertEquals(BINARY.length, heaven.files().download("my-site", "/srv/blob", out));
        assertArrayEquals(BINARY, out.toByteArray());
        assertEquals(Map.of("computer", "my-site", "download", "/srv/blob"), lobby.seen.get(1).query());

        assertEquals(0, heaven.files().upload("my-site", "/srv/empty", new byte[0]).bytes());
        out.reset();
        assertEquals(0, heaven.files().download("my-site", "/srv/empty", out));
        assertEquals(0, out.size());
    }

    @Test
    void localFilesStreamBothWaysAndLeaveNoPartFile() throws IOException {
        Files.write(dir.resolve("app.tar"), BINARY);
        heaven.files().upload("my-site", "/srv/app.tar", dir.resolve("app.tar"), 0600);
        assertArrayEquals(BINARY, lobby.files.get("/srv/app.tar"));
        assertEquals(BINARY.length, heaven.files().download("my-site", "/srv/app.tar", dir.resolve("copy.tar")));
        assertArrayEquals(BINARY, Files.readAllBytes(dir.resolve("copy.tar")));
        assertEquals(List.of("app.tar", "copy.tar"), names());
    }

    @Test
    void aStreamGoesUpAsItIsReadAndStaysOpen() throws IOException {
        Pipe pipe = new Pipe(BINARY, BINARY, BINARY);
        boolean[] closed = {false};
        InputStream source = new java.io.FilterInputStream(pipe.in) {
            @Override
            public void close() {
                closed[0] = true;
            }
        };
        assertEquals(3L * BINARY.length, heaven.files().upload("my-site", "/srv/piped", source).bytes());
        assertEquals(3 * BINARY.length, lobby.files.get("/srv/piped").length);
        assertFalse(closed[0]); // the caller's to close
    }

    @Test
    void aRefusalComesBeforeTheFileIsRead() throws IOException {
        Pipe pipe = new Pipe("first bytes".getBytes(StandardCharsets.UTF_8));
        HeavenException e = assertThrows(HeavenException.class, () -> heaven.files().upload("missing", "/srv/x", pipe.in));
        assertEquals(List.of(HeavenException.NOT_FOUND, 404, "req-files"), List.of(e.kind(), e.status(), e.heavenRequestId()));
        assertEquals("first bytes", new String(pipe.in.readNBytes(11), StandardCharsets.UTF_8)); // never read
        assertEquals(HeavenException.NOT_FOUND, assertThrows(HeavenException.class,
                () -> heaven.files().upload("missing", "/srv/x", new byte[8 << 20])).kind());
        assertEquals(HeavenException.DENIED, assertThrows(HeavenException.class,
                () -> heaven.files().upload("my-site", "/root/x", "data".getBytes(StandardCharsets.UTF_8))).kind());
        assertEquals(HeavenException.NOT_FOUND, assertThrows(HeavenException.class,
                () -> heaven.files().download("my-site", "/srv/none", new ByteArrayOutputStream())).kind());
        assertEquals(4, lobby.seen.size());
    }

    @Test
    void busyBeforeTheFileIsSentAgainEvenFromAStream() throws IOException {
        lobby.script.add("busy");
        Pipe pipe = new Pipe(BINARY);
        assertEquals(BINARY.length, heaven.files().upload("my-site", "/srv/after-busy", pipe.in).bytes());
        assertEquals(2, lobby.seen.size());
        assertEquals(List.of(Duration.ofMillis(500)), slept);
    }

    @Test
    void anUploadWhoseAnswerIsLostIsSentAgainFromWhatCanBeReadAgain() throws IOException {
        lobby.script.add("lose_answer");
        assertEquals(BINARY.length, heaven.files().upload("my-site", "/srv/again", BINARY).bytes());
        lobby.script.add("lose_answer");
        Files.write(dir.resolve("f"), BINARY);
        assertEquals(BINARY.length, heaven.files().upload("my-site", "/srv/again", dir.resolve("f")).bytes());
        assertArrayEquals(BINARY, lobby.files.get("/srv/again"));
        assertEquals(4, lobby.seen.size());
    }

    @Test
    void aStreamWhoseAnswerIsLostIsUnknownAndNeverSentAgain() throws IOException {
        lobby.script.add("lose_answer");
        Pipe pipe = new Pipe(BINARY);
        HeavenException e = assertThrows(HeavenException.class, () -> heaven.files().upload("my-site", "/srv/once", pipe.in));
        assertEquals(HeavenException.UNKNOWN, e.kind());
        assertTrue(e.getMessage().contains("sent whole"), e.getMessage());
        assertEquals(1, lobby.seen.size());
    }

    @Test
    void aStreamCutShortLeavesTheFileUnchangedAndIsNeverSentAgain() throws IOException {
        lobby.files.put("/srv/old", "old".getBytes(StandardCharsets.UTF_8));
        lobby.script.add("cut_upload");
        // Far more than a machine buffers between the client and the server
        // (a loopback connection takes a few MiB, more on a busy machine), so
        // the cut always comes before the end. Made as it is read: 75 MiB.
        byte[][] big = new byte[1024][];
        java.util.Arrays.fill(big, BINARY);
        Pipe pipe = new Pipe(big);
        HeavenException e = assertThrows(HeavenException.class, () -> heaven.files().upload("my-site", "/srv/old", pipe.in));
        assertEquals(HeavenException.UNAVAILABLE, e.kind());
        assertTrue(e.getMessage().matches("(?s).*cut short after \\d+ bytes, so the file is unchanged.*"), e.getMessage());
        assertArrayEquals("old".getBytes(StandardCharsets.UTF_8), lobby.files.get("/srv/old"));
        assertEquals(1, lobby.seen.size());
    }

    @Test
    void aSourceThatFailsIsItsOwnError() {
        IOException broken = new IOException("disk read failed");
        InputStream source = new InputStream() {
            int calls;

            @Override
            public int read() throws IOException {
                throw broken;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (calls++ == 0) {
                    b[off] = 's';
                    return 1;
                }
                throw broken;
            }
        };
        assertSame(broken, assertThrows(IOException.class, () -> heaven.files().upload("my-site", "/srv/x", source)));
        assertFalse(lobby.files.containsKey("/srv/x"));
    }

    @Test
    void aDownloadCutShortThrowsAfterTheBytesItWrote() throws IOException {
        lobby.files.put("/srv/big", BINARY);
        lobby.script.add("cut_download");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DownloadCutException e = assertThrows(DownloadCutException.class, () -> heaven.files().download("my-site", "/srv/big", out));
        assertEquals(HeavenException.UNAVAILABLE, e.kind());
        // The JDK's client can drop the last bytes that reached it when the
        // connection breaks (issue #2554), so out may hold less than the half
        // sent, but always exactly bytes() of the file's start.
        assertTrue(e.bytes() > 0 && e.bytes() <= BINARY.length / 2, "bytes " + e.bytes());
        assertArrayEquals(java.util.Arrays.copyOf(BINARY, (int) e.bytes()), out.toByteArray());
        assertEquals(1, lobby.seen.size());
    }

    @Test
    void aFileDownloadCutShortStartsOverAndNeverLeavesAPartialFile() throws IOException {
        lobby.files.put("/srv/big", BINARY);
        Path dest = dir.resolve("big");
        lobby.script.add("cut_download");
        assertEquals(BINARY.length, heaven.files().download("my-site", "/srv/big", dest));
        assertArrayEquals(BINARY, Files.readAllBytes(dest));

        Files.writeString(dest, "kept");
        Files.setPosixFilePermissions(dest, PosixFilePermissions.fromString("rw-r-----"));
        lobby.script.addAll(List.of("cut_download", "cut_download", "cut_download"));
        assertThrows(DownloadCutException.class, () -> heaven.files().download("my-site", "/srv/big", dest));
        assertEquals("kept", Files.readString(dest));
        assertEquals(List.of("big"), names());

        assertEquals(HeavenException.NOT_FOUND, assertThrows(HeavenException.class,
                () -> heaven.files().download("my-site", "/srv/none", dest)).kind());
        assertEquals("kept", Files.readString(dest));
        assertEquals(List.of("big"), names());

        heaven.files().download("my-site", "/srv/big", dest);
        assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(dest))); // kept
    }

    @Test
    void aProxyAnswerToADownloadIsSentAgain() throws IOException {
        lobby.files.put("/srv/f", "data".getBytes(StandardCharsets.UTF_8));
        lobby.script.add("proxy_502");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        heaven.files().download("my-site", "/srv/f", out);
        assertEquals("data", out.toString(StandardCharsets.UTF_8));
        assertEquals(2, lobby.seen.size());
    }

    @Test
    void aDestinationThatFailsIsItsOwnError() {
        lobby.files.put("/srv/f", BINARY);
        IOException full = new IOException("No space left on device");
        OutputStream sink = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw full;
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                throw full;
            }
        };
        assertSame(full, assertThrows(IOException.class, () -> heaven.files().download("my-site", "/srv/f", sink)));
        assertEquals(1, lobby.seen.size());
    }

    @Test
    void aDownloadThatStopsMovingEnds() throws IOException {
        Heaven quick = client(Duration.ofMillis(500));
        lobby.files.put("/srv/big", BINARY);
        lobby.script.add("stall_download");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DownloadCutException e = assertThrows(DownloadCutException.class, () -> quick.files().download("my-site", "/srv/big", out));
        assertTrue(e.getMessage().contains("no progress"), e.getMessage());
        assertEquals(BINARY.length / 2, e.bytes());
    }

    @Test
    void argumentsAreCheckedBeforeAnythingIsSent() {
        assertThrows(IllegalArgumentException.class, () -> heaven.files().upload("my-site", "", new byte[1]));
        assertThrows(IllegalArgumentException.class, () -> heaven.files().upload("my-site", "/srv/x", new byte[1], 010000));
        assertThrows(IllegalArgumentException.class, () -> heaven.files().upload("my-site", "/srv/x", new byte[1], -1));
        assertThrows(NullPointerException.class, () -> heaven.files().upload("my-site", "/srv/x", (InputStream) null));
        assertThrows(IllegalArgumentException.class, () -> heaven.files().download("", "/srv/x", new ByteArrayOutputStream()));
        assertEquals(0, lobby.seen.size());
    }

    List<String> names() throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).sorted().collect(Collectors.toList());
        }
    }

    /** A pipe written by its own thread, read once, as a socket or a process's output is. */
    static final class Pipe {
        final PipedInputStream in = new PipedInputStream(1 << 16);

        Pipe(byte[]... chunks) throws IOException {
            PipedOutputStream out = new PipedOutputStream(in);
            Thread t = new Thread(() -> {
                try (out) {
                    for (byte[] c : chunks) out.write(c);
                } catch (IOException ignored) {
                    // the reader stopped
                }
            });
            t.setDaemon(true);
            t.start();
        }
    }

    /**
     * The stand-in. {@code script} holds one step per request, in order:
     * {@code busy} (refused before the file, nothing changed),
     * {@code proxy_502}, {@code lose_answer} (the whole file read, then no
     * answer), {@code cut_upload} (some of the file, then the connection
     * broken), {@code cut_download} (half the file, then the connection
     * broken) and {@code stall_download} (half the file, then nothing).
     */
    static final class FileLobby implements AutoCloseable {
        record Seen(String method, Map<String, String> query, Map<String, String> headers) {}

        final Map<String, byte[]> files = new ConcurrentHashMap<>();
        final List<Seen> seen = Collections.synchronizedList(new ArrayList<>());
        final Deque<String> script = new java.util.concurrent.ConcurrentLinkedDeque<>();
        private final ServerSocket server;
        private final List<Socket> open = Collections.synchronizedList(new ArrayList<>());

        FileLobby() throws IOException {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread t = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket s = server.accept();
                        open.add(s);
                        Thread h = new Thread(() -> serve(s));
                        h.setDaemon(true);
                        h.start();
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            t.setDaemon(true);
            t.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            server.close();
            synchronized (open) {
                for (Socket s : open) s.close();
            }
        }

        private void serve(Socket s) {
            try (s; InputStream in = s.getInputStream(); OutputStream out = s.getOutputStream()) {
                String[] line = readLine(in).split(" ");
                Map<String, String> headers = new LinkedHashMap<>();
                for (String h = readLine(in); !h.isEmpty(); h = readLine(in)) {
                    int i = h.indexOf(':');
                    headers.put(h.substring(0, i).trim().toLowerCase(Locale.ROOT), h.substring(i + 1).trim());
                }
                Map<String, String> q = new LinkedHashMap<>();
                String target = line[1];
                if (target.contains("?")) {
                    for (String pair : target.substring(target.indexOf('?') + 1).split("&")) {
                        String[] kv = pair.split("=", 2);
                        q.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
                    }
                }
                seen.add(new Seen(line[0], q, headers));
                String step = script.poll();
                if ("proxy_502".equals(step)) {
                    answer(out, 502, "text/html", "<html>bad gateway</html>".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                if ("busy".equals(step)) {
                    refuse(out, 429, "busy", "The Computer is busy.");
                    return;
                }
                if ("missing".equals(q.get("computer"))) {
                    refuse(out, 404, "not_found", "No Computer \"missing\" that you can access.");
                    return;
                }
                if (line[0].equals("POST")) {
                    String path = q.get("upload");
                    if (path.startsWith("/root/")) {
                        refuse(out, 403, "denied", "Could not write \"" + path + "\": permission denied.");
                        return;
                    }
                    if ("100-continue".equalsIgnoreCase(headers.get("expect"))) {
                        out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                    }
                    ByteArrayOutputStream body = new ByteArrayOutputStream();
                    while (true) {
                        int size = Integer.parseInt(readLine(in).split(";")[0].trim(), 16);
                        if (size == 0) {
                            readLine(in);
                            break;
                        }
                        body.write(in.readNBytes(size));
                        readLine(in);
                        if ("cut_upload".equals(step)) return; // some of the file, then the connection breaks
                    }
                    if ("lose_answer".equals(step)) return; // the whole file, and no answer
                    files.put(path, body.toByteArray());
                    answer(out, 200, "application/json", Json.write(Map.of("version", 1, "data", Map.of("path", path, "bytes", body.size())))
                            .getBytes(StandardCharsets.UTF_8));
                    return;
                }
                byte[] data = files.get(q.get("download"));
                if (data == null) {
                    refuse(out, 404, "not_found", "Could not read \"" + q.get("download") + "\": no such file or directory.");
                    return;
                }
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                int half = data.length / 2;
                chunk(out, data, 0, half);
                out.flush();
                if ("cut_download".equals(step)) return; // the host stopped: no last chunk
                if ("stall_download".equals(step)) {
                    Thread.sleep(30_000); // nothing more, until the client gives up
                    return;
                }
                chunk(out, data, half, data.length - half);
                out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            } catch (IOException | RuntimeException | InterruptedException e) {
                // the client broke off: the old file stays
            }
        }

        private static void chunk(OutputStream out, byte[] data, int off, int len) throws IOException {
            if (len == 0) return;
            out.write((Integer.toHexString(len) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(data, off, len);
            out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
        }

        private static void refuse(OutputStream out, int status, String kind, String message) throws IOException {
            answer(out, status, "application/json", Json.write(Map.of("version", 1, "error", Map.of("kind", kind, "message", message)))
                    .getBytes(StandardCharsets.UTF_8));
        }

        private static void answer(OutputStream out, int status, String type, byte[] body) throws IOException {
            out.write(("HTTP/1.1 " + status + " X\r\nContent-Type: " + type + "\r\nHeaven-Request-Id: req-files\r\nContent-Length: " + body.length
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            for (int c = in.read(); c != '\n'; c = in.read()) {
                if (c < 0) throw new IOException("closed");
                if (c != '\r') b.write(c);
            }
            return b.toString(StandardCharsets.US_ASCII);
        }
    }
}
