package dev.heaven.sdk;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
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
import java.util.zip.GZIPOutputStream;

/**
 * A stand-in for Heaven's lobby on a loopback port. It records each request
 * and answers from a script (one reply per request, in order) or, once the
 * script is used up, from {@code fallback}.
 */
final class FakeHeaven implements AutoCloseable {
    /** One request as the fake saw it. */
    record Seen(String method, String path, Map<String, List<String>> query, Map<String, String> headers, byte[] body) {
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
        Reply header(String k, String v) {
            Map<String, String> h = new LinkedHashMap<>(headers);
            h.put(k, v);
            return new Reply(status, body, h, drop, cutShort);
        }
    }

    static Reply ok(Object data) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("version", 1);
        env.put("data", data);
        return json(200, env);
    }

    static Reply refusal(int status, Map<String, Object> error) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("version", 1);
        env.put("error", error);
        Reply r = json(status, env);
        if (error.get("retry_after") != null) r = r.header("Retry-After", String.valueOf(error.get("retry_after")));
        return r;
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
    volatile boolean gzipAnswers;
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

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    Seen last() {
        return seen.get(seen.size() - 1);
    }

    List<String> paths() {
        synchronized (seen) {
            return seen.stream().map(Seen::path).toList();
        }
    }

    private void serve(HttpExchange ex) throws IOException {
        byte[] body;
        try (InputStream in = ex.getRequestBody()) {
            body = in.readAllBytes();
        }
        Map<String, String> headers = new LinkedHashMap<>();
        ex.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), v.get(0)));
        Seen s = new Seen(ex.getRequestMethod(), ex.getRequestURI().getRawPath(), parseQuery(ex.getRequestURI().getRawQuery()), headers, body);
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
        if (gzipAnswers && !r.cutShort()) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try (GZIPOutputStream gz = new GZIPOutputStream(buf)) {
                gz.write(out);
            }
            out = buf.toByteArray();
            h.put("Content-Encoding", "gzip");
        }
        h.putIfAbsent("Heaven-Request-Id", "req-from-fake");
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
