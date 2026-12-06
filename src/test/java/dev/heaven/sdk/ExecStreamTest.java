package dev.heaven.sdk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** execStream against a loopback lobby that writes its answer a line at a time. */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ExecStreamTest {
    /** What one request's handler does with its exchange. */
    interface Handler {
        void handle(HttpExchange ex) throws Exception;
    }

    /** Writes the stream's lines, each flushed as it is written. */
    static final class Lines {
        final OutputStream os;

        Lines(HttpExchange ex) throws IOException {
            ex.getResponseHeaders().set("Content-Type", "application/x-ndjson");
            ex.getResponseHeaders().set("Heaven-Request-Id", "req-stream");
            ex.sendResponseHeaders(200, 0);
            os = ex.getResponseBody();
            // The stream begins before its first line, as the lobby's does:
            // newer JDKs' HttpServer holds the headers until a flush.
            os.flush();
        }

        Lines line(String json) throws IOException {
            os.write((json + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
            return this;
        }

        Lines out(String stream, byte[] data) throws IOException {
            return line("{\"" + stream + "\":\"" + Base64.getEncoder().encodeToString(data) + "\"}");
        }
    }

    private HttpServer server;
    private final AtomicInteger requests = new AtomicInteger();
    private final List<Map<String, Object>> bodies = new ArrayList<>();
    private final List<String> accepts = new ArrayList<>();
    private final List<String> keys = new ArrayList<>();
    private final List<String> queries = new ArrayList<>();

    private Heaven lobby(Handler h) throws IOException {
        return lobby(h, Heaven.builder());
    }

    private Heaven lobby(Handler h, Heaven.Builder b) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "stream-lobby");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", ex -> {
            requests.incrementAndGet();
            byte[] body;
            try (InputStream in = ex.getRequestBody()) {
                body = in.readAllBytes();
            }
            synchronized (this) {
                accepts.add(ex.getRequestHeaders().getFirst("Accept"));
                keys.add(ex.getRequestHeaders().getFirst("Idempotency-Key"));
                queries.add(ex.getRequestURI().getRawQuery());
                String type = ex.getRequestHeaders().getFirst("Content-Type");
                bodies.add("application/json".equals(type) ? Fields.map(Json.parse(new String(body, StandardCharsets.UTF_8))) : Map.of("bytes", body.length));
            }
            try {
                h.handle(ex);
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e);
            }
            ex.close();
        });
        server.start();
        return b.apiKey("heaven1-dummy-key").baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private static void refuse(HttpExchange ex, int status, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
    }

    @Test
    void outputArrivesBeforeTheCommandEnds() throws Exception {
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch ended = new CountDownLatch(1);
        Heaven heaven = lobby(ex -> {
            Lines out = new Lines(ex).out("stdout", "building\n".getBytes(StandardCharsets.UTF_8));
            // The command goes on until the client has the first output.
            if (!read.await(10, TimeUnit.SECONDS)) throw new IOException("the client never read the first output");
            out.out("stdout", "done\n".getBytes(StandardCharsets.UTF_8)).line("{\"exit_code\":0}");
            ended.countDown();
        });
        try (ExecStream run = heaven.execStream("blog", "make")) {
            var it = run.iterator();
            assertEquals("building\n", it.next().text());
            assertEquals(1, ended.getCount(), "the first output came only after the command ended");
            read.countDown();
            assertEquals("done\n", it.next().text());
            assertFalse(it.hasNext());
            assertEquals(0, run.exitCode());
            assertEquals("req-stream", run.heavenRequestId());
        }
        assertEquals("application/x-ndjson", accepts.get(0));
        assertNull(keys.get(0), "exec takes no request ID");
        assertEquals(Map.of("computer", "blog", "command", "make"), bodies.get(0));
    }

    @Test
    void stdoutAndStderrArriveApartAsBytesAndANonZeroExitIsTheAnswer() throws Exception {
        byte[] binary = {0, 1, (byte) 0xff, (byte) 0xe2, '\n'};
        Heaven heaven = lobby(ex -> new Lines(ex)
                .out("stdout", binary)
                .out("stderr", "warning: x\n".getBytes(StandardCharsets.UTF_8))
                .out("stdout", "more".getBytes(StandardCharsets.UTF_8))
                .line("{\"later\":true}") // a line this SDK does not know is skipped
                .line("{\"exit_code\":3}"));
        ByteArrayOutputStream stdout = new ByteArrayOutputStream(), stderr = new ByteArrayOutputStream();
        try (ExecStream run = heaven.execStream("blog", "make")) {
            assertEquals(3, run.copyTo(stdout, stderr));
            assertEquals(3, run.exitCode());
        }
        byte[] want = new byte[binary.length + 4];
        System.arraycopy(binary, 0, want, 0, binary.length);
        System.arraycopy("more".getBytes(StandardCharsets.UTF_8), 0, want, binary.length, 4);
        assertArrayEquals(want, stdout.toByteArray());
        assertEquals("warning: x\n", stderr.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aCutStreamIsUnknownAndNeverSentAgain() throws Exception {
        Heaven heaven = lobby(ex -> {
            new Lines(ex).out("stdout", "half".getBytes(StandardCharsets.UTF_8));
            throw new IOException("cut on purpose"); // the connection closes mid-answer
        });
        List<String> got = new ArrayList<>();
        ExecStreamException e;
        try (ExecStream run = heaven.execStream("blog", "deploy")) {
            e = assertThrows(ExecStreamException.class, () -> {
                for (ExecStream.Chunk c : run) got.add(c.text());
            });
            assertThrows(ExecStreamException.class, run::exitCode);
        }
        assertEquals(List.of("half"), got, "output before the cut is delivered");
        assertTrue(e.is(HeavenException.UNKNOWN) && e.isUnknownOutcome());
        assertFalse(e.fromHeaven());
        assertEquals(1, requests.get(), "a command is never run again");
    }

    @Test
    void aStreamThatEndsWithoutItsExitStatusIsUnknown() throws Exception {
        Heaven heaven = lobby(ex -> new Lines(ex).out("stdout", "x".getBytes(StandardCharsets.UTF_8)));
        try (ExecStream run = heaven.execStream("blog", "deploy")) {
            ExecStreamException e = assertThrows(ExecStreamException.class, () -> run.copyTo(OutputStream.nullOutputStream(), OutputStream.nullOutputStream()));
            assertFalse(e.fromHeaven());
        }
        stop();
        Heaven garbled = lobby(ex -> new Lines(ex).line("{\"stdout\":\"not base64!\"}").line("{\"exit_code\":0}"));
        try (ExecStream run = garbled.execStream("blog", "deploy")) {
            assertThrows(ExecStreamException.class, () -> run.iterator().hasNext());
        }
        assertEquals(2, requests.get());
    }

    @Test
    void theLobbysErrorLineEndsTheStreamWithItsMessage() throws Exception {
        String message = "The connection closed before the command finished, so whether it ran is unknown. Check the Computer before running it again.";
        Heaven heaven = lobby(ex -> new Lines(ex)
                .out("stderr", "partial\n".getBytes(StandardCharsets.UTF_8))
                .line(Json.write(Map.of("error", message))));
        try (ExecStream run = heaven.execStream("blog", "deploy")) {
            var it = run.iterator();
            assertTrue(it.next().stderr());
            ExecStreamException e = assertThrows(ExecStreamException.class, it::hasNext);
            assertTrue(e.fromHeaven(), "the lobby said how it ended");
            assertEquals(message, e.getMessage());
            assertEquals(HeavenException.UNKNOWN, e.kind());
            assertEquals("req-stream", e.heavenRequestId());
        }
        assertEquals(1, requests.get());
    }

    @Test
    void aRefusalBeforeTheStreamIsTheOrdinaryErrorAndIsNotSentAgain() throws Exception {
        Heaven heaven = lobby(ex -> refuse(ex, 409,
                "{\"version\":1,\"error\":{\"kind\":\"conflict\",\"message\":\"blog is paused. Run `resume blog` first.\",\"action\":{\"command\":\"resume\",\"line\":\"resume blog\"}}}"));
        HeavenException e = assertThrows(HeavenException.class, () -> heaven.execStream("blog", "make"));
        assertFalse(e instanceof ExecStreamException);
        assertTrue(e.is(HeavenException.CONFLICT) && e.fromHeaven());
        assertEquals(409, e.status());
        assertEquals("resume blog", e.action().line());
        stop();

        // Heaven's busy said the command did not run; it is still not run again for you.
        Heaven busy = lobby(ex -> refuse(ex, 429, "{\"version\":1,\"error\":{\"kind\":\"busy\",\"message\":\"The host is busy, so the command did not run.\"}}"));
        HeavenException b = assertThrows(HeavenException.class, () -> busy.execStream("blog", "make"));
        assertTrue(b.is(HeavenException.BUSY));
        stop();

        // A proxy's 502 may come after the command started: unknown, not resent.
        Heaven proxied = lobby(ex -> {
            byte[] page = "<html>bad gateway</html>".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(502, page.length);
            ex.getResponseBody().write(page);
        });
        HeavenException p = assertThrows(HeavenException.class, () -> proxied.execStream("blog", "make"));
        assertTrue(p.is(HeavenException.UNKNOWN) && !p.fromHeaven());
        assertEquals(3, requests.get(), "each was sent once");
    }

    @Test
    void closingEarlyEndsTheRequest() throws Exception {
        CountDownLatch gone = new CountDownLatch(1);
        Heaven heaven = lobby(ex -> {
            Lines out = new Lines(ex);
            try {
                for (int i = 0; i < 300; i++) {
                    out.out("stdout", ("line " + i + "\n").getBytes(StandardCharsets.UTF_8));
                    Thread.sleep(20);
                }
            } catch (IOException e) {
                gone.countDown(); // the client went away: the lobby stops the command
                throw e;
            }
        });
        ExecStream run = heaven.execStream("blog", "tail -f log");
        var it = run.iterator();
        assertEquals("line 0\n", it.next().text());
        run.close();
        assertTrue(gone.await(10, TimeUnit.SECONDS), "the lobby saw the request end");
        ExecStreamException e = assertThrows(ExecStreamException.class, run::exitCode);
        assertFalse(e.fromHeaven());
    }

    @Test
    void theStreamHasItsOwnTimeout() throws Exception {
        // A short requestTimeout does not cut a stream that outlasts it.
        Heaven heaven = lobby(ex -> {
            Lines out = new Lines(ex).out("stdout", "a".getBytes(StandardCharsets.UTF_8));
            Thread.sleep(800);
            out.line("{\"exit_code\":0}");
        }, Heaven.builder().requestTimeout(Duration.ofMillis(200)).streamTimeout(Duration.ofSeconds(20)));
        try (ExecStream run = heaven.execStream("blog", "sleep 1")) {
            assertEquals(0, run.copyTo(OutputStream.nullOutputStream(), OutputStream.nullOutputStream()));
        }
        stop();

        // The stream timeout ends a quiet one, as unknown, and says so. Several
        // at once, so that a timer of the JDK's would end some of them first.
        CountDownLatch release = new CountDownLatch(1);
        Heaven quiet = lobby(ex -> {
            new Lines(ex);
            release.await(20, TimeUnit.SECONDS);
        }, Heaven.builder().streamTimeout(Duration.ofMillis(500)));
        long t0 = System.nanoTime();
        ExecutorService readers = Executors.newFixedThreadPool(20);
        try {
            List<Future<String>> ends = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                ends.add(readers.submit(() -> {
                    try (ExecStream run = quiet.execStream("blog", "sleep 600")) {
                        return assertThrows(ExecStreamException.class, () -> run.iterator().hasNext()).getMessage();
                    }
                }));
            }
            for (Future<String> end : ends) {
                String message = end.get();
                assertTrue(message.contains("stream timeout"), message);
            }
        } finally {
            release.countDown();
            readers.shutdownNow();
        }
        assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5));
    }

    @Test
    void largeInputGoesAsTheRequestBody() throws Exception {
        Heaven heaven = lobby(ex -> new Lines(ex).line("{\"exit_code\":0}"));
        byte[] input = new byte[Heaven.EXEC_JSON_STDIN_LIMIT + 1];
        try (ExecStream run = heaven.execStream("blog", "tar xf -", input)) {
            assertEquals(0, run.copyTo(OutputStream.nullOutputStream(), OutputStream.nullOutputStream()));
        }
        assertEquals(Map.of("bytes", input.length), bodies.get(0));
        assertEquals("computer=blog&command=tar%20xf%20-", queries.get(0));
    }
}
