package dev.heaven.sdk;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.zip.GZIPInputStream;

/**
 * A client for running commands in Heaven sandboxes. Use {@link #sandboxes()} with a CLI sign-in or project key.
 *
 * <pre>{@code
 * var api = Heaven.fromEnvironment().sandboxes();
 * try (var box = api.create(null, null, 60, Duration.ofMinutes(1))) {
 *     var job = box.execDetached("uname -s", null);
 *     var result = box.result(job.job()).waitFor(Duration.ofMinutes(1));
 *     System.out.print(result.text());
 * }
 * }</pre>
 *
 * <p>The Computer API ({@link #computers()}, {@link #operations()},
 * {@link #exec} and {@link #command}) and the following retry rules
 * apply to legacy pools.
 *
 * <p>Retries follow docs/API.md, "Retries". A read, or a change sent with a
 * request ID, is sent again (up to {@code maxRetries} more times) after a lost
 * connection, a timeout, an answer that is not Heaven's, or Heaven's
 * {@code busy}, {@code rate_limited}, {@code unavailable} or {@code unknown};
 * a change carries the same {@code Idempotency-Key} each time, so a repeat
 * answers the first attempt and never does it twice. Any other change,
 * {@code exec} included, is sent again only when nothing can have happened:
 * the connection was never made, or Heaven itself answered {@code busy},
 * {@code rate_limited} or {@code unavailable}. Its lost answer is thrown as
 * {@code unknown}.
 *
 * <p>The credential goes only to the client's origin: HTTPS, or HTTP to a
 * loopback address for tests. Redirects are never followed. A client is safe
 * to share between threads.
 */
public final class Heaven {
    /** This SDK's version, sent in {@code User-Agent}. */
    public static final String VERSION = "0.7.0";

    /** The deployment used when neither a domain nor HEAVEN_DOMAIN is given. */
    public static final String DEFAULT_DOMAIN = "heaven.dev";

    /** {@code exec}'s {@code stdin} in JSON is at most 1 MiB; more is sent as the body. */
    public static final int EXEC_JSON_STDIN_LIMIT = 1 << 20;

    private static final String MODE_IDEMPOTENT = "idempotent";
    static final String MODE_ONCE = "once";
    static final Set<String> NOTHING_CHANGED = Set.of(HeavenException.BUSY, HeavenException.RATE_LIMITED, HeavenException.UNAVAILABLE);
    private static final Map<Integer, String> STATUS_KINDS = Map.of(
            400, HeavenException.INVALID,
            401, HeavenException.UNAUTHENTICATED,
            402, HeavenException.PAYMENT_REQUIRED,
            403, HeavenException.DENIED,
            404, HeavenException.NOT_FOUND,
            409, HeavenException.CONFLICT,
            429, HeavenException.BUSY,
            502, HeavenException.UNAVAILABLE,
            503, HeavenException.UNAVAILABLE,
            504, HeavenException.UNAVAILABLE);

    private final String apiKey;
    private final String loginProject;
    private final URI origin;
    final Duration requestTimeout;
    private final Duration sandboxFileTimeout;
    private final Duration streamTimeout;
    final int maxRetries;
    private final Duration maxRetryWait;
    final HttpClient http;
    private final Sandboxes sandboxes = new Sandboxes(this);
    private final Computers computers = new Computers(this);
    private final Operations operations = new Operations(this);
    private final ComputerFiles files = new ComputerFiles(this);
    private volatile Map<String, Map<String, Object>> catalog;
    // Tests replace it to record waits instead of sleeping.
    volatile Sleeper sleeper = d -> Thread.sleep(d.toMillis(), (int) (d.toNanos() % 1_000_000));

    interface Sleeper {
        void sleep(Duration d) throws InterruptedException;
    }

    Heaven(Builder b, Map<String, String> env) {
        String key = b.apiKey != null ? b.apiKey : env.get("HEAVEN_API_KEY");
        String base = b.baseUrl;
        if (key == null && base == null && b.domain == null) {
            ProjectLogin login = ProjectLogin.read(env);
            key = login.token;
            base = "https://" + login.host;
            loginProject = login.project;
        } else {
            loginProject = null;
        }
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("No credential: set HEAVEN_API_KEY or pass apiKey().");
        }
        if (key.chars().anyMatch(c -> c < 0x21 || c > 0x7e)) {
            throw new IllegalArgumentException("The credential holds a character a header cannot carry.");
        }
        this.apiKey = key;
        if (base == null) {
            String domain = b.domain != null ? b.domain : env.get("HEAVEN_DOMAIN");
            base = "https://" + (domain == null || domain.isEmpty() ? DEFAULT_DOMAIN : domain);
        }
        this.origin = checkedOrigin(base);
        this.requestTimeout = positive(b.requestTimeout, "requestTimeout");
        this.sandboxFileTimeout = b.sandboxFileTimeout;
        this.streamTimeout = positive(b.streamTimeout, "streamTimeout");
        if (b.maxRetries < 0) throw new IllegalArgumentException("maxRetries is 0 or more.");
        this.maxRetries = b.maxRetries;
        this.maxRetryWait = b.maxRetryWait;
        this.http = HttpClient.newBuilder()
                .connectTimeout(positive(b.connectTimeout, "connectTimeout"))
                .followRedirects(HttpClient.Redirect.NEVER)
                .version("https".equals(origin.getScheme()) ? HttpClient.Version.HTTP_2 : HttpClient.Version.HTTP_1_1)
                .build();
    }

    /** A client from HEAVEN_API_KEY and HEAVEN_DOMAIN. Without a key, sandbox requests use the project saved by hvn auth login. */
    public static Heaven fromEnvironment() {
        return builder().build();
    }

    /** The project selected by this client's API key. */
    public Sandboxes sandboxes() {
        return sandboxes;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Computers: list, read, create, delete. */
    public Computers computers() {
        return computers;
    }

    /** Operations: read and wait. */
    public Operations operations() {
        return operations;
    }

    /** Files in a Computer: upload and download. */
    public ComputerFiles files() {
        return files;
    }

    /** The origin requests go to, such as {@code https://heaven.dev}. */
    public URI origin() {
        return origin;
    }

    /**
     * A fresh request ID. Choose one before the first attempt of a change and
     * pass it to every attempt of that same change.
     */
    public static String newRequestId() {
        return UUID.randomUUID().toString();
    }

    @Override
    public String toString() {
        return "Heaven{origin=" + origin + "}";
    }

    // Running commands.

    /**
     * Runs one shell command in a Computer, as {@code ssh NAME CMD} does,
     * and answers its combined output and exit status. A non-zero exit is the
     * answer, not an exception.
     *
     * <p>The lobby gives the command 30 seconds and 1 MiB of output; a longer
     * job starts itself in the background ({@code nohup CMD >LOG 2>&1 &}). A
     * command is never sent again once it may have started: a lost answer is
     * thrown as {@code unknown}, and only the Computer can say whether it ran.
     */
    public ExecResult exec(String computer, String command) {
        return exec(computer, command, null);
    }

    /**
     * {@link #exec(String, String)} with {@code stdin} as the command's
     * standard input: in the JSON body up to 1 MiB, otherwise as the request
     * body with the fields in the query.
     */
    public ExecResult exec(String computer, String command, byte[] stdin) {
        Objects.requireNonNull(computer, "computer");
        Objects.requireNonNull(command, "command");
        Call call;
        if (stdin != null && stdin.length > EXEC_JSON_STDIN_LIMIT) {
            Map<String, Object> q = new LinkedHashMap<>();
            q.put("computer", computer);
            q.put("command", command);
            call = new Call("POST", "/v1/computer/exec", q, null, stdin.clone(), null, MODE_ONCE);
        } else {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("computer", computer);
            body.put("command", command);
            if (stdin != null) body.put("stdin", Base64.getEncoder().encodeToString(stdin));
            call = new Call("POST", "/v1/computer/exec", null, body, null, null, MODE_ONCE);
        }
        return ExecResult.fromJson(call(call).dataMap());
    }

    // Streamed commands.

    /**
     * Runs one shell command in a Computer and answers its output as it is
     * written, standard output and standard error apart, then its exit
     * status ({@code Accept: application/x-ndjson}). It runs for up to the
     * lobby's hour, with no limit on its output, under
     * {@code streamTimeout} rather than {@code requestTimeout}.
     *
     * <p>A refusal before the command starts throws {@link HeavenException}
     * here. Once the stream begins, the {@link ExecStream} gives the output,
     * and one that ends without an exit status throws
     * {@link ExecStreamException}. It is never sent again, whatever
     * happens. Close the stream (try-with-resources) to end the command
     * early.
     */
    public ExecStream execStream(String computer, String command) {
        return execStream(computer, command, null);
    }

    /**
     * {@link #execStream(String, String)} with {@code stdin} as the
     * command's standard input: in the JSON body up to 1 MiB, otherwise as
     * the request body with the fields in the query.
     */
    public ExecStream execStream(String computer, String command, byte[] stdin) {
        Objects.requireNonNull(computer, "computer");
        Objects.requireNonNull(command, "command");
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("computer", computer);
        fields.put("command", command);
        Call c;
        if (stdin != null && stdin.length > EXEC_JSON_STDIN_LIMIT) {
            c = new Call("POST", "/v1/computer/exec", fields, null, stdin.clone(), null, MODE_ONCE);
        } else {
            if (stdin != null) fields.put("stdin", Base64.getEncoder().encodeToString(stdin));
            c = new Call("POST", "/v1/computer/exec", null, fields, null, null, MODE_ONCE);
        }
        long deadline = System.nanoTime() + streamTimeout.toNanos();
        // The stream is not compressed, so each line arrives as it is
        // written; its begun answer carries no envelope. It has no request
        // timeout: from Java 26 that also ends the body, racing the
        // stream's own deadline with a message that does not name it. The
        // wait below bounds the answer's start, and ExecStream the rest.
        HttpRequest req = HttpRequest.newBuilder(httpRequest(c, uri(c)),
                        (name, value) -> !name.equalsIgnoreCase("Accept") && !name.equalsIgnoreCase("Accept-Encoding"))
                .setHeader("Accept", "application/x-ndjson")
                .build();
        CompletableFuture<HttpResponse<InputStream>> future = http.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream());
        HttpResponse<InputStream> resp;
        try {
            resp = future.get(streamTimeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw streamLost("No answer within the stream timeout (" + streamTimeout + ").");
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw streamLost("Interrupted before the answer arrived.");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof HttpConnectTimeoutException || cause instanceof ConnectException) {
                throw new HeavenException(ApiError.of(HeavenException.UNAVAILABLE,
                        "Could not connect to " + origin + ": " + cause.getMessage() + ". Nothing was sent.", null, null), 0, null, false);
            }
            throw streamLost("The connection failed: " + cause + ".");
        }
        String type = resp.headers().firstValue("Content-Type").orElse("");
        String heavenId = resp.headers().firstValue("Heaven-Request-Id").orElse(null);
        if (resp.statusCode() == 200 && type.toLowerCase(Locale.ROOT).startsWith("application/x-ndjson")) {
            return new ExecStream(resp.body(), heavenId, streamTimeout, deadline);
        }
        // Not a stream: the lobby's refusal before the command started, or
        // an answer that is not Heaven's, read as any other answer is.
        byte[] body;
        try (InputStream in = resp.body()) {
            body = in.readNBytes(1 << 20);
        } catch (IOException e) {
            body = new byte[0];
        }
        try {
            answer(new Buffered(resp, body), c);
        } catch (Lost e) {
            throw new HeavenException(ApiError.of(HeavenException.UNKNOWN, lostMessage(e.getMessage(), c), null, e.retryAfter), 0, heavenId, false);
        }
        throw new HeavenException(ApiError.of(HeavenException.UNKNOWN,
                "HTTP " + resp.statusCode() + " from " + origin + c.path + " without a stream. " + lostMessage("", c).strip(), null, null),
                resp.statusCode(), heavenId, false);
    }

    private HeavenException streamLost(String reason) {
        return new HeavenException(ApiError.of(HeavenException.UNKNOWN,
                reason + " The command may have run: check inside the Computer before running it again.", null, null), 0, null, false);
    }

    /** A streamed answer read whole, so it is read as any other answer. */
    record Buffered(HttpResponse<InputStream> r, byte[] body) implements HttpResponse<byte[]> {
        public int statusCode() { return r.statusCode(); }
        public HttpRequest request() { return r.request(); }
        public java.util.Optional<HttpResponse<byte[]>> previousResponse() { return java.util.Optional.empty(); }
        public java.net.http.HttpHeaders headers() { return r.headers(); }
        public java.util.Optional<javax.net.ssl.SSLSession> sslSession() { return r.sslSession(); }
        public URI uri() { return r.uri(); }
        public HttpClient.Version version() { return r.version(); }
    }

    // Any command.

    /**
     * Sends any command in the catalog by its name ({@code "pool rename"})
     * with its fields as the command reference names them, and answers the
     * lobby's answer. A command that takes a request ID is sent with one as
     * its {@code Idempotency-Key}: a new one, which the answer carries.
     */
    public Response command(String name, Map<String, ?> fields) {
        return command(name, fields, null);
    }

    /**
     * {@link #command(String, Map)} with your own request ID, for a command
     * that takes one (a {@code request-id} flag in the catalog). Passing one
     * to a command that takes none is refused before sending.
     */
    public Response command(String name, Map<String, ?> fields, String requestId) {
        Map<String, Object> entry = catalog().get(name);
        if (entry == null) {
            throw new IllegalArgumentException("No command \"" + name + "\" in the catalog: see GET /v1/command/.");
        }
        Map<String, Object> route = Fields.map(entry, "route");
        if (route.isEmpty()) {
            throw new IllegalArgumentException("`" + name + "` has no HTTPS endpoint; it runs over SSH only.");
        }
        boolean takesId = takesRequestId(entry);
        if (requestId != null && !takesId) {
            throw new IllegalArgumentException("`" + name + "` takes no request ID (" + docs("request-ids") + ").");
        }
        Map<String, Object> sent = new LinkedHashMap<>();
        if (fields != null) sent.putAll(fields);
        if (sent.containsKey("request_id")) {
            throw new IllegalArgumentException("Pass the request ID as the requestId argument, not a field.");
        }
        String view = Fields.str(route, "view");
        String action = Fields.str(route, "action");
        if (view != null && !view.isEmpty()) sent.put("view", view);
        if (action != null && !action.isEmpty()) sent.put("action", action);
        String method = Fields.text(route, "method");
        String path = Fields.text(route, "path");
        if ("GET".equals(method)) return call(Call.read(path, sent));
        String id = takesId ? (requestId == null ? newRequestId() : checkedRequestId(requestId)) : null;
        return call(new Call(method, path, null, sent, null, id, takesId ? MODE_IDEMPOTENT : MODE_ONCE));
    }

    /**
     * The command catalog by name and alias: each command's {@code route},
     * {@code fields}, {@code flags} and {@code retry}, as
     * {@code GET /v1/command/} answers it. Read once and kept.
     */
    public Map<String, Map<String, Object>> catalog() {
        Map<String, Map<String, Object>> c = catalog;
        if (c == null) {
            synchronized (this) {
                c = catalog;
                if (c == null) {
                    Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
                    for (Object o : Fields.list(call(Call.read("/v1/command/", Map.of())).dataMap(), "commands")) {
                        Map<String, Object> entry = Fields.map(o);
                        String n = Fields.str(entry, "name");
                        if (n == null) continue;
                        byName.put(n, entry);
                        for (String alias : Fields.strings(entry, "aliases")) byName.putIfAbsent(alias, entry);
                    }
                    catalog = c = Collections.unmodifiableMap(byName);
                }
            }
        }
        return c;
    }

    /** Whether a catalog entry's command takes a request ID, as the heaven program decides it: a {@code request-id} flag. */
    static boolean takesRequestId(Map<String, Object> entry) {
        for (Object f : Fields.list(entry, "flags")) {
            if ("request-id".equals(Fields.str(Fields.map(f), "name"))) return true;
        }
        return false;
    }

    // The wire.

    /**
     * Sends one request to this client's origin and answers it, throwing a
     * {@link HeavenException} for a refusal.
     *
     * <p>{@code path} is an absolute path on the origin ({@code /v1/...}),
     * with no host, query, fragment or dot segment of its own. A
     * {@code GET} sends {@code fields} in the query (a collection repeats
     * its field); any other method sends them as JSON. {@code requestId} is
     * the {@code Idempotency-Key}; a change sent without one is never sent
     * again after a lost answer.
     */
    public Response request(String method, String path, Map<String, ?> fields, String requestId) {
        String m = method.toUpperCase(Locale.ROOT);
        Map<String, Object> f = fields == null ? Map.of() : new LinkedHashMap<>(fields);
        if ("GET".equals(m)) {
            if (requestId != null) throw new IllegalArgumentException("A read takes no request ID.");
            return call(Call.read(path, f));
        }
        String id = requestId == null ? null : checkedRequestId(requestId);
        return call(new Call(m, path, null, f, null, id, id != null ? MODE_IDEMPOTENT : MODE_ONCE));
    }

    /** One request as the SDK sends it. */
    static final class Call {
        final String method;
        final String path;
        final Map<String, Object> query;
        final Map<String, Object> body;
        final byte[] content;
        final String requestId;
        final String mode;
        Duration timeout;
        Integer retries;

        Call(String method, String path, Map<String, Object> query, Map<String, Object> body, byte[] content, String requestId, String mode) {
            this.method = method;
            this.path = path;
            this.query = query;
            this.body = body;
            this.content = content;
            this.requestId = requestId;
            this.mode = mode;
        }

        static Call read(String path, Map<String, Object> query) {
            return new Call("GET", path, query, null, null, null, MODE_IDEMPOTENT);
        }

        static Call change(String path, Map<String, Object> body, String requestId) {
            return new Call("POST", path, null, body, null, requestId, requestId != null ? MODE_IDEMPOTENT : MODE_ONCE);
        }

        static Call upload(String path, Map<String, Object> query, byte[] data, String key) {
            return new Call("POST", path, query, null, data, key, MODE_IDEMPOTENT);
        }

        /** A DELETE with no body, repeated only with the same request ID. */
        static Call delete(String path, String requestId) {
            return new Call("DELETE", path, null, null, null, Objects.requireNonNull(requestId), MODE_IDEMPOTENT);
        }

        Call timeout(Duration d) {
            timeout = d;
            return this;
        }

        Call retries(int n) {
            retries = n;
            return this;
        }
    }

    /** The connection failed before the request could have reached Heaven. */
    private static final class NotSent extends Exception {
        private static final long serialVersionUID = 1L;

        NotSent(String m) {
            super(m, null, false, false);
        }
    }

    /** The request may have reached Heaven, but no answer of Heaven's came back. */
    static final class Lost extends Exception {
        private static final long serialVersionUID = 1L;
        final transient Integer retryAfter;

        Lost(String m, Integer retryAfter) {
            super(m, null, false, false);
            this.retryAfter = retryAfter;
        }
    }

    Response call(Call c) {
        boolean change = !"GET".equals(c.method);
        if (MODE_IDEMPOTENT.equals(c.mode) && change && c.requestId == null) {
            throw new IllegalStateException("Only a change sent with a request ID may be repeated after a lost answer.");
        }
        URI uri = uri(c);
        HttpRequest req = httpRequest(c, uri);
        int limit = c.retries != null ? c.retries : maxRetries;
        for (int attempt = 0; ; attempt++) {
            HeavenException err;
            try {
                return send(req, c);
            } catch (NotSent e) {
                err = new HeavenException(ApiError.of(HeavenException.UNAVAILABLE,
                        "Could not connect to " + origin + ": " + e.getMessage() + ". Nothing was sent.", c.requestId, null), 0, null, false);
                // Nothing reached Heaven, so nothing changed: safe to send again.
                if (attempt < limit && waitBeforeRetry(err, attempt)) continue;
                throw err;
            } catch (Lost e) {
                err = change
                        ? new HeavenException(ApiError.of(HeavenException.UNKNOWN, lostMessage(e.getMessage(), c), c.requestId, e.retryAfter), 0, null, false)
                        : new HeavenException(ApiError.of(HeavenException.UNAVAILABLE, e.getMessage() + " A read changes nothing; send it again.", null, e.retryAfter), 0, null, false);
            } catch (HeavenException e) {
                err = e;
            }
            boolean retryable;
            if (MODE_IDEMPOTENT.equals(c.mode)) {
                retryable = NOTHING_CHANGED.contains(err.kind()) || err.is(HeavenException.UNKNOWN);
            } else {
                // Only Heaven's own word that nothing changed; a proxy's 429
                // or 503 cannot say whether the lobby acted.
                retryable = NOTHING_CHANGED.contains(err.kind()) && err.fromHeaven();
            }
            if (!retryable || attempt >= limit || !waitBeforeRetry(err, attempt)) throw err;
        }
    }

    /** Waits before the next attempt; false when the wait is too long or interrupted. */
    boolean waitBeforeRetry(HeavenException err, int attempt) {
        Duration wait = err.retryAfter() != null
                ? Duration.ofSeconds(err.retryAfter())
                : Duration.ofMillis(Math.min(500L << Math.min(attempt, 10), 8_000L));
        if (wait.compareTo(maxRetryWait) > 0) return false;
        try {
            pause(wait);
            return true;
        } catch (HeavenException interrupted) {
            return false;
        }
    }

    void pause(Duration d) {
        try {
            sleeper.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HeavenException(ApiError.of(HeavenException.UNAVAILABLE, "Interrupted while waiting to send again.", null, null), 0, null, false);
        }
    }

    private Response send(HttpRequest req, Call c) throws NotSent, Lost {
        HttpResponse<byte[]> resp;
        Duration fallback = Sandboxes.isFiles(c.path) ? sandboxFileTimeout : requestTimeout;
        Duration timeout = c.timeout != null ? c.timeout : fallback;
        CompletableFuture<HttpResponse<byte[]>> future = http.sendAsync(req, HttpResponse.BodyHandlers.ofByteArray());
        try {
            resp = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new Lost("No answer within " + timeout.toSeconds() + "s.", null);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new Lost("Interrupted before the answer arrived.", null);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof HttpConnectTimeoutException || cause instanceof ConnectException) {
                throw new NotSent(String.valueOf(cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage()));
            }
            throw new Lost("The connection failed: " + cause + ".", null);
        }
        return answer(resp, c);
    }

    Response answer(HttpResponse<byte[]> resp, Call c) throws Lost {
        int status = resp.statusCode();
        String heavenId = resp.headers().firstValue("Heaven-Request-Id").orElse(null);
        Integer headerWait = retryAfterHeader(resp.headers().firstValue("Retry-After").orElse(null));
        String where = origin + c.path;
        if (status >= 300 && status < 400) {
            // Never followed: a redirect would carry the credential, or a
            // change's body, somewhere this client was not pointed at.
            String to = resp.headers().firstValue("Location").orElse("nowhere");
            throw new HeavenException(ApiError.of(HeavenException.REDIRECT,
                    "HTTP " + status + " from " + where + ": a redirect to " + to + ", not followed. Point the client at the deployment's own origin.",
                    c.requestId, null), status, heavenId, false);
        }
        Object envelope = null;
        try {
            byte[] raw = resp.body();
            String encoding = resp.headers().firstValue("Content-Encoding").orElse("");
            if ("gzip".equalsIgnoreCase(encoding.trim())) raw = gunzip(raw);
            if (Sandboxes.isFiles(c.path) && c.method.equals("GET") && status == 200) {
                return new Response(raw, status, lowerCase(resp.headers().map()), heavenId, null);
            }
            if (raw.length > 0) envelope = Json.parse(new String(raw, StandardCharsets.UTF_8));
        } catch (IOException | IllegalArgumentException garbled) {
            envelope = null;
        }
        Map<String, Object> env = Fields.map(envelope);
        if (Sandboxes.isProjectRoute(c.path) && envelope instanceof Map<?, ?>) {
            if (status == 200 || status == 202) env = Map.of("version", 1, "data", env);
            else if (env.get("error") instanceof String message && env.get("code") instanceof String code) {
                env = Map.of("version", 1, "error", Map.of("kind", code, "message", message));
            }
        }
        Map<String, Object> error = Fields.map(env, "error");
        if (!error.isEmpty() && env.get("version") instanceof Number v && v.intValue() == 1 && status >= 400) {
            ApiError e = ApiError.fromJson(error);
            if (e.retryAfter() == null && headerWait != null) e = e.withRetryAfter(headerWait);
            if (e.requestId() == null && c.requestId != null) e = e.withRequestId(c.requestId);
            throw new HeavenException(e, status, heavenId, true);
        }
        boolean heavens = status >= 200 && status < 300 && env.get("version") instanceof Number v && v.intValue() == 1 && env.containsKey("data");
        if (!heavens) {
            // Not Heaven's answer: a proxy's page, or one cut short or
            // garbled. A read may be read again; a change's outcome is
            // unknown unless the status says it was refused outright.
            String message = "HTTP " + status + " from " + where + " without Heaven's answer.";
            boolean change = !"GET".equals(c.method);
            String kind = STATUS_KINDS.get(status);
            if (kind == null && !change) kind = HeavenException.UNAVAILABLE;
            if (change && (kind == null || status == 429 || status >= 500)) throw new Lost(message, headerWait);
            throw new HeavenException(ApiError.of(kind, message, c.requestId, headerWait), status, heavenId, false);
        }
        Integer exit = null;
        String exitHeader = resp.headers().firstValue("Heaven-Exit-Status").orElse(null);
        if (exitHeader != null) {
            try {
                exit = Integer.valueOf(exitHeader.trim());
            } catch (NumberFormatException ignored) {
                exit = null;
            }
        }
        return new Response(env.get("data"), status, lowerCase(resp.headers().map()), heavenId, exit);
    }

    HttpRequest httpRequest(Call c, URI uri) {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                .header("Authorization", "Bearer " + apiKey)
                .header("Accept", "application/json")
                .header("Accept-Encoding", "gzip")
                .header("User-Agent", "heaven-java/" + VERSION);
        if (c.requestId != null) b.header("Idempotency-Key", c.requestId);
        HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.noBody();
        if (c.body != null) {
            body = HttpRequest.BodyPublishers.ofString(Json.write(c.body), StandardCharsets.UTF_8);
            b.header("Content-Type", "application/json");
        } else if (c.content != null) {
            body = HttpRequest.BodyPublishers.ofByteArray(c.content);
            b.header("Content-Type", "application/octet-stream");
        }
        return b.method(c.method, body).build();
    }

    URI uri(Call c) {
        String path = checkedPath(c.path);
        String s = origin + path;
        Map<String, Object> query = c.query;
        if (loginProject != null) {
            if (!Sandboxes.isProjectRoute(path)) {
                throw new IllegalArgumentException("Use an API key for calls outside the signed-in project.");
            }
            if (query != null && !loginProject.equals(query.getOrDefault("project", loginProject))) {
                throw new IllegalArgumentException("Choose the project with hvn project use.");
            }
            query = query == null ? new LinkedHashMap<>() : new LinkedHashMap<>(query);
            query.put("project", loginProject);
        }
        if (query != null && !query.isEmpty()) s += "?" + encodeQuery(query);
        URI u = URI.create(s);
        if (!Objects.equals(u.getScheme(), origin.getScheme()) || !Objects.equals(u.getRawAuthority(), origin.getRawAuthority())) {
            throw new IllegalArgumentException(c.path + " would leave " + origin + ".");
        }
        return u;
    }

    // Checks.

    /** A request ID: 1 to 128 visible ASCII characters, as a header carries it. */
    static String checkedRequestId(String id) {
        if (id.isEmpty() || id.length() > 128 || id.chars().anyMatch(ch -> ch < 0x21 || ch > 0x7e)) {
            throw new IllegalArgumentException("A request ID is 1 to 128 visible ASCII characters.");
        }
        return id;
    }

    static String checkedPath(String path) {
        boolean bad = !path.startsWith("/") || path.startsWith("//")
                || path.chars().anyMatch(ch -> ch <= 0x20 || ch == 0x7f || ch == '?' || ch == '#' || ch == '\\' || ch == '@' || ch == '%' || ch > 0x7e);
        if (!bad) {
            for (String seg : path.split("/", -1)) {
                if (seg.equals(".") || seg.equals("..")) bad = true;
            }
        }
        if (bad) throw new IllegalArgumentException("\"" + path + "\" is not a path on the origin, such as /v1/computer/.");
        return path;
    }

    static URI checkedOrigin(String base) {
        URI u;
        try {
            u = new URI(base);
        } catch (java.net.URISyntaxException e) {
            throw new IllegalArgumentException("The base URL must be an origin, https://HOST[:PORT], not " + base + ".");
        }
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        String path = u.getRawPath() == null ? "" : u.getRawPath();
        if (!(scheme.equals("https") || scheme.equals("http")) || u.getHost() == null || u.getRawUserInfo() != null
                || !(path.isEmpty() || path.equals("/")) || u.getRawQuery() != null || u.getRawFragment() != null) {
            throw new IllegalArgumentException("The base URL must be an origin, https://HOST[:PORT], not " + base + ".");
        }
        if (scheme.equals("http") && !isLoopback(u.getHost())) {
            throw new IllegalArgumentException("http:// would send the credential in the clear; use https:// (http:// is for a loopback address in tests).");
        }
        return URI.create(scheme + "://" + u.getRawAuthority());
    }

    static boolean isLoopback(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        if (h.equals("localhost") || h.equals("[::1]") || h.equals("::1")) return true;
        String[] parts = h.split("\\.", -1);
        if (parts.length != 4 || !parts[0].equals("127")) return false;
        for (String p : parts) {
            if (!p.matches("[0-9]{1,3}") || Integer.parseInt(p) > 255) return false;
        }
        return true;
    }

    static String encodeQuery(Map<String, ?> query) {
        List<String> pairs = new ArrayList<>();
        for (Map.Entry<String, ?> e : query.entrySet()) {
            Collection<?> values = e.getValue() instanceof Collection<?> c ? c : List.of(e.getValue());
            for (Object v : values) {
                String s;
                if (v instanceof Boolean b) s = b ? "true" : "false";
                else if (v instanceof String || v instanceof Number) s = v.toString();
                else throw new IllegalArgumentException("Query field " + e.getKey() + " cannot be "
                        + (v == null ? "null" : v.getClass().getSimpleName()) + "; a read takes strings, numbers, booleans and lists of them.");
                pairs.add(enc(e.getKey()) + "=" + enc(s));
            }
        }
        return String.join("&", pairs);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static Integer retryAfterHeader(String v) {
        if (v == null) return null;
        String t = v.trim();
        if (t.isEmpty() || t.length() > 9 || !t.chars().allMatch(Character::isDigit)) return null; // a date: back off instead
        return Integer.valueOf(t);
    }

    private static byte[] gunzip(byte[] raw) throws IOException {
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(raw))) {
            return in.readAllBytes();
        }
    }

    private static Map<String, List<String>> lowerCase(Map<String, List<String>> headers) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        headers.forEach((k, v) -> out.put(k.toLowerCase(Locale.ROOT), List.copyOf(v)));
        return Collections.unmodifiableMap(out);
    }

    private String lostMessage(String reason, Call c) {
        if (c.requestId != null) {
            return reason + " The outcome is unknown: send the same request again with request ID " + c.requestId + ".";
        }
        if ("/v1/computer/exec".equals(c.path)) {
            return reason + " The command may have run: check inside the Computer before running it again.";
        }
        return reason + " The outcome is unknown: check what it changes before sending it again (" + docs("lost-responses") + ").";
    }

    /** A section of the deployment's own page on operations and retries. */
    private String docs(String section) {
        return origin + "/docs/reference/retries#" + section;
    }

    private static Duration positive(Duration d, String name) {
        if (d == null || d.isNegative() || d.isZero()) throw new IllegalArgumentException(name + " must be positive.");
        return d;
    }

    /** How a {@link Heaven} client is made. */
    public static final class Builder {
        private String apiKey;
        private String domain;
        private String baseUrl;
        private Duration connectTimeout = Duration.ofSeconds(10);
        private Duration requestTimeout = Duration.ofSeconds(60);
        private Duration sandboxFileTimeout = Duration.ofSeconds(90);
        private Duration streamTimeout = Duration.ofMinutes(61);
        private int maxRetries = 2;
        private Duration maxRetryWait = Duration.ofSeconds(30);

        private Builder() {}

        /** The bearer credential: a project key, API key or a signed {@code heaven0} token. Default: HEAVEN_API_KEY. */
        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        /** The deployment, as the heaven program's HEAVEN_DOMAIN. Default: HEAVEN_DOMAIN, or heaven.dev. */
        public Builder domain(String domain) {
            this.domain = domain;
            return this;
        }

        /** The origin to send to, in place of the domain: {@code https://HOST[:PORT]}, or {@code http://} to a loopback address. */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /** How long to wait for a connection. Default 10 seconds. */
        public Builder connectTimeout(Duration d) {
            this.connectTimeout = d;
            return this;
        }

        /**
         * How long to wait for each whole answer. Defaults to 90 seconds for
         * sandbox files and 60 seconds for other requests. An operation wait asks for longer by itself.
         */
        public Builder requestTimeout(Duration d) {
            this.requestTimeout = d;
            this.sandboxFileTimeout = d;
            return this;
        }

        /**
         * How long {@link Heaven#execStream} waits for a command's exit
         * status, from sending it. Default 61 minutes: the lobby stops a
         * streamed command after an hour, and the minute more lets its last
         * line arrive.
         */
        public Builder streamTimeout(Duration d) {
            this.streamTimeout = d;
            return this;
        }

        /** How many more times a request may be sent (see {@link Heaven}). Default 2; 0 sends each once. */
        public Builder maxRetries(int n) {
            this.maxRetries = n;
            return this;
        }

        /** The longest {@code retry_after} to wait out; a longer one is thrown at once. Default 30 seconds. */
        public Builder maxRetryWait(Duration d) {
            this.maxRetryWait = Objects.requireNonNull(d);
            return this;
        }

        public Heaven build() {
            return new Heaven(this, System.getenv());
        }
    }
}
