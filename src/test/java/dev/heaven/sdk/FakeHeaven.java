package dev.heaven.sdk;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * A stand-in for Heaven on a loopback port. It records each request and
 * answers from a script (one reply per request, in order) or, once the script
 * is used up, from {@code fallback}. Its clients never sleep: a wait moves
 * {@code now} on.
 */
final class FakeHeaven implements AutoCloseable {
    static {
        // Without it each answer takes 40 ms longer.
        System.setProperty("sun.net.httpserver.nodelay", "true");
    }

    static final Reply DELETED = sandbox("deleted");

    /** Seconds since the test began, as the client sees them. */
    volatile double now;
    /** One request as the fake saw it. */
    record Seen(String method, String path, Map<String, List<String>> query, Map<String, String> headers, byte[] body, double at) {
        String line() {
            String wait = one("wait_seconds");
            return method + " " + path + (wait == null ? "" : "?wait_seconds=" + wait);
        }

        String key() {
            return header("Idempotency-Key");
        }

        Map<String, Object> json() {
            return Fields.map(Json.parse(new String(body, StandardCharsets.UTF_8)));
        }

        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        String one(String field) {
            List<String> v = query.get(field);
            return v == null ? null : v.get(0);
        }
    }

    /** One answer: a status, a body and headers; or a dropped or cut-short connection. */
    record Reply(int status, byte[] body, Map<String, String> headers, boolean drop, boolean cutShort) {
        Object parsed() {
            return Json.parse(new String(body, StandardCharsets.UTF_8));
        }
    }

    static Reply refusal(int status, String code, Object... details) {
        var error = fields("code", code, "message", "It says why.");
        error.putAll(fields(details));
        return json(status, Map.of("error", error));
    }

    static Reply sandbox(String state, Object... more) {
        var box = fields("sandbox", "s", "name", "web", "state", state, "run", "r", "labels", Map.of(), "created_at", "2026-12-21T17:20:04Z");
        box.putAll(fields(more));
        return json(200, box);
    }

    static Reply job(String state, Object... more) {
        var job = fields("sandbox", "s", "job", "j", "state", state, "encoding", "utf-8", "stdout", "", "stderr", "", "truncated", false, "next", "0.0");
        job.putAll(fields(more));
        return json(200, job);
    }

    static Map<String, Object> fields(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) out.put((String) pairs[i], pairs[i + 1]);
        return out;
    }

    static Reply json(int status, Object body) {
        return new Reply(status, Json.write(body).getBytes(StandardCharsets.UTF_8), Map.of("Content-Type", "application/json"), false, false);
    }

    static Reply raw(int status, String body, String contentType) {
        return new Reply(status, body.getBytes(StandardCharsets.UTF_8), Map.of("Content-Type", contentType), false, false);
    }

    /** Close the connection without answering, as a lost answer looks to a client. */
    static final Reply DROP = new Reply(0, new byte[0], Map.of(), true, false);

    /** Begin a 200 answer, then close it before the body is whole. */
    static Reply cutShort(String partial) {
        return new Reply(200, partial.getBytes(StandardCharsets.UTF_8), Map.of("Content-Type", "application/json"), false, true);
    }

    final List<Seen> seen = Collections.synchronizedList(new ArrayList<>());
    private final Deque<Reply> script = new ArrayDeque<>();
    private volatile Function<Seen, Reply> fallback = s -> raw(500, "no reply scripted", "text/plain");
    private final HttpServer server;

    FakeHeaven(Reply... replies) {
        script.addAll(List.of(replies));
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/", this::serve);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "fake-heaven");
            t.setDaemon(true);
            return t;
        }));
        server.start();
    }

    FakeHeaven fallback(Function<Seen, Reply> f) {
        this.fallback = f;
        return this;
    }

    Heaven client() {
        return client(5);
    }

    Heaven client(int maxRetries) {
        var client = Heaven.builder().apiKey("project-key").baseUrl(url()).maxRetries(maxRetries).build();
        client.clock = clock();
        return client;
    }

    Heaven.Clock clock() {
        return new Heaven.Clock() {
            @Override
            public long nanos() { return (long) (now * 1e9); }

            @Override
            public void sleep(Duration d) throws InterruptedException {
                if (Thread.interrupted()) throw new InterruptedException();
                now += d.toNanos() / 1e9;
            }
        };
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    Seen last() {
        return seen.get(seen.size() - 1);
    }

    List<String> lines() {
        synchronized (seen) {
            return seen.stream().map(Seen::line).toList();
        }
    }

    private void serve(HttpExchange ex) throws IOException {
        byte[] body;
        try (InputStream in = ex.getRequestBody()) {
            body = in.readAllBytes();
        }
        Map<String, String> headers = new LinkedHashMap<>();
        ex.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), v.get(0)));
        Seen s = new Seen(ex.getRequestMethod(), ex.getRequestURI().getRawPath(), parseQuery(ex.getRequestURI().getRawQuery()), headers, body, now);
        seen.add(s);
        Reply r;
        synchronized (script) {
            r = script.isEmpty() ? null : script.poll();
        }
        if (r == null) r = fallback.apply(s);
        if (r.drop()) {
            // An exception from the handler makes the server close the
            // connection without an answer.
            throw new IOException("dropped on purpose");
        }
        byte[] out = r.body();
        Map<String, String> h = new LinkedHashMap<>(r.headers());
        h.forEach((k, v) -> ex.getResponseHeaders().set(k, v));
        if (r.cutShort()) {
            ex.sendResponseHeaders(r.status(), out.length + 1000L);
            OutputStream os = ex.getResponseBody();
            os.write(out);
            os.flush();
            throw new IOException("cut short on purpose");
        }
        ex.sendResponseHeaders(r.status(), out.length == 0 ? -1 : out.length);
        if (out.length > 0) {
            try (OutputStream os = ex.getResponseBody()) {
                os.write(out);
            }
        }
        ex.close();
    }

    static Map<String, List<String>> parseQuery(String raw) {
        Map<String, List<String>> q = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return q;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            q.computeIfAbsent(k, x -> new ArrayList<>()).add(v);
        }
        return q;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
