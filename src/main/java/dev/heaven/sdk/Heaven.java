package dev.heaven.sdk;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * A client for Linux sandboxes. Use {@link #sandboxes()}.
 *
 * <pre>{@code
 * var api = Heaven.fromEnvironment().sandboxes();
 * try (var box = api.create()) {
 *     System.out.print(box.exec("uname -s").stdout());
 * }
 * }</pre>
 *
 * <p>When Heaven is busy or restarting, or when the connection is lost, a
 * request is sent again up to three times. Every change carries an idempotency
 * key, so it is never done twice.
 *
 * <p>The key goes only to the client's origin: HTTPS, or HTTP to a loopback
 * address for tests. Redirects are never followed. A client is safe to share
 * between threads.
 */
public final class Heaven {
    /** This SDK's version, sent in {@code User-Agent}. */
    public static final String VERSION = "0.10.0";

    /** The deployment used when neither a domain nor HEAVEN_DOMAIN is given. */
    public static final String DEFAULT_DOMAIN = "heaven.dev";

    /** The longest wait that Heaven can ask for between two tries, in seconds. */
    private static final int MAX_RETRY = 60;
    /** How long an interrupted create still waits to learn which sandbox it made. */
    private static final Duration RECEIPT = Duration.ofSeconds(10);
    private static final Pattern FILES = Pattern.compile("/v2/sandboxes/[A-Za-z0-9_-]{1,64}/files");

    private final String apiKey;
    private final String loginProject;
    private final URI origin;
    private final Duration requestTimeout;
    private final Duration fileTimeout;
    private final int maxRetries;
    private final HttpClient http;
    private final Sandboxes sandboxes = new Sandboxes(this);
    // Tests replace it.
    volatile Clock clock = new Clock() {};

    /** The time that waits are measured with. */
    interface Clock {
        default long nanos() { return System.nanoTime(); }

        default void sleep(Duration d) throws InterruptedException { TimeUnit.NANOSECONDS.sleep(d.toNanos()); }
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
            throw new IllegalArgumentException("Set HEAVEN_API_KEY or pass apiKey().");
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
        this.requestTimeout = positive(b.requestTimeout == null ? Duration.ofSeconds(60) : b.requestTimeout, "requestTimeout");
        this.fileTimeout = b.requestTimeout == null ? Duration.ofSeconds(90) : b.requestTimeout;
        if (b.maxRetries < 0) throw new IllegalArgumentException("maxRetries is 0 or more.");
        this.maxRetries = b.maxRetries;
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

    /** The sandboxes of the project that the key belongs to. */
    public Sandboxes sandboxes() {
        return sandboxes;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** The origin requests go to, such as {@code https://heaven.dev}. */
    public URI origin() {
        return origin;
    }

    /**
     * A new key for a change. Make it before you send the change, and save it
     * if you may need to send it again.
     */
    public static String newIdempotencyKey() {
        return UUID.randomUUID().toString();
    }

    @Override
    public String toString() {
        return "Heaven{origin=" + origin + "}";
    }

    /**
     * Send one request and return its decoded answer, or throw a
     * {@link HeavenException}. Every other method is built on it.
     *
     * <p>{@code path} is an address of the API such as {@code /v2/sandboxes}.
     * A {@code GET} sends {@code fields} in the query, and any other method
     * sends them as JSON. {@code idempotencyKey} can be null. A change then
     * gets a new one.
     */
    public Map<String, Object> request(String method, String path, Map<String, ?> fields, String idempotencyKey) {
        var call = new Call(method.toUpperCase(Locale.ROOT), path);
        Map<String, Object> sent = fields == null ? Map.of() : new LinkedHashMap<>(fields);
        if (call.change()) {
            call.body = sent;
            if (idempotencyKey != null) call.key(idempotencyKey);
        } else {
            call.query = sent;
        }
        return Fields.map(send(call));
    }

    /** One request as the SDK sends it. */
    static final class Call {
        final String method;
        final String path;
        Map<String, Object> query = Map.of();
        Map<String, Object> body;
        byte[] content;
        String key;
        /** How long Heaven may hold the answer, in seconds. */
        int hold;
        /** The wait that this request is part of. Its end is also the request's. */
        Sandboxes.Wait wait;
        /** Whether to wait for the answer of an interrupted request, for a short time. */
        boolean needsReceipt;

        Call(String method, String path) {
            this.method = method;
            this.path = path;
            if (change()) key = newIdempotencyKey();
        }

        boolean change() { return !method.equals("GET"); }

        boolean files() { return FILES.matcher(path).matches(); }

        Call key(String value) {
            key = checkedKey(value);
            return this;
        }
    }

    /** The same request can be sent again. {@code error} is for the last try. */
    private static final class Again extends Exception {
        private static final long serialVersionUID = 1L;
        final transient HeavenException error;

        Again(HeavenException error) {
            super(null, null, false, false);
            this.error = error;
        }
    }

    Object send(Call c) {
        HttpRequest req = httpRequest(c, uri(c));
        Duration timeout = (c.files() ? fileTimeout : requestTimeout).plusSeconds(c.hold);
        for (int attempt = 0; ; attempt++) {
            HeavenException error;
            Duration limit = c.wait == null ? timeout : c.wait.atMost(timeout);
            try {
                return sendOnce(req, c, limit);
            } catch (TimeoutException e) {
                if (limit.compareTo(timeout) < 0) throw c.wait.late.get();
                error = noAnswer("Heaven did not answer in time.", null, c.key);
            } catch (Again again) {
                error = again.error;
            }
            Integer asked = error.retryAfterSeconds();
            if (attempt >= maxRetries || (asked != null && asked > MAX_RETRY)) {
                // The end of a wait explains a read that failed because of it.
                if (c.wait != null) c.wait.left();
                throw error;
            }
            // Callers that were refused together must not come back together.
            double step = Math.min(500 * Math.pow(2, attempt), 5000) * ThreadLocalRandom.current().nextDouble(0.5, 1.5);
            Duration delay = Duration.ofSeconds(asked == null ? 0 : asked).plusMillis((long) step);
            pause(c.wait == null ? delay : c.wait.atMost(delay), c.key);
        }
    }

    void pause(Duration d, String key) {
        try {
            clock.sleep(d);
        } catch (InterruptedException e) {
            throw interrupted(key);
        }
    }

    private static HeavenException interrupted(String key) {
        Thread.currentThread().interrupt();
        return new HeavenException("interrupted", "Your thread was interrupted while it waited for Heaven." + after(key),
                null, Map.of(), key);
    }

    /** A read changed nothing. A change may have been made before its answer was lost. */
    private static String after(String key) {
        return key == null ? " Try again in a moment."
                : " The change may or may not have been made. Send it again with idempotency key " + key
                        + " to find out. It is never made twice.";
    }

    private static HeavenException noAnswer(String why, Integer status, String key) {
        return new HeavenException("no_answer", why + after(key), status, Map.of(), key);
    }

    private Object sendOnce(HttpRequest req, Call c, Duration timeout) throws Again, TimeoutException {
        CompletableFuture<HttpResponse<byte[]>> future = http.sendAsync(req, HttpResponse.BodyHandlers.ofByteArray());
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return answer(future.get(timeout.toNanos(), TimeUnit.NANOSECONDS), c);
                } catch (InterruptedException e) {
                    if (!c.needsReceipt || interrupted) throw interrupted(c.key);
                    interrupted = true;
                    if (timeout.compareTo(RECEIPT) > 0) timeout = RECEIPT;
                }
            }
        } catch (ExecutionException e) {
            throw new Again(noAnswer("The connection to Heaven failed.", null, c.key));
        } finally {
            future.cancel(true);
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static Object answer(HttpResponse<byte[]> resp, Call c) throws Again {
        int status = resp.statusCode();
        boolean ok = status >= 200 && status < 300;
        Object answer = null;
        try {
            byte[] raw = resp.body();
            if ("gzip".equalsIgnoreCase(resp.headers().firstValue("Content-Encoding").orElse("").trim())) raw = gunzip(raw);
            if (c.files() && !c.change() && status == 200) return raw;
            answer = Json.parse(new String(raw, StandardCharsets.UTF_8));
        } catch (IOException | IllegalArgumentException garbled) {
            answer = null;
        }
        if (ok && answer instanceof Map<?, ?>) return answer;
        Map<String, Object> problem = Fields.map(Fields.map(answer), "error");
        String code = Fields.str(problem, "code");
        String message = Fields.str(problem, "message");
        if (code != null && message != null) {
            var error = new HeavenException(code, message, status, problem, c.key);
            // This field alone says that the same request can be sent again.
            if (error.retryAfterSeconds() != null) throw new Again(error);
            throw error;
        }
        // A proxy's page, or an answer that was cut short.
        var error = noAnswer("HTTP " + status + " came back without an answer from Heaven.", status, c.key);
        if (ok || status == 502 || status == 503 || status == 504) throw new Again(error);
        throw error;
    }

    HttpRequest httpRequest(Call c, URI uri) {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                .header("Authorization", "Bearer " + apiKey)
                .header("Accept", "application/json")
                .header("Accept-Encoding", "gzip")
                .header("User-Agent", "heaven-java/" + VERSION);
        if (c.key != null) b.header("Idempotency-Key", c.key);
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
            if (!loginProject.equals(query.getOrDefault("project", loginProject))) {
                throw new IllegalArgumentException("Choose the project with hvn project use.");
            }
            query = new LinkedHashMap<>(query);
            query.put("project", loginProject);
        }
        if (!query.isEmpty()) s += "?" + encodeQuery(query);
        URI u = URI.create(s);
        if (!Objects.equals(u.getScheme(), origin.getScheme()) || !Objects.equals(u.getRawAuthority(), origin.getRawAuthority())) {
            throw new IllegalArgumentException(c.path + " would leave " + origin + ".");
        }
        return u;
    }

    // Checks.

    /** 1 to 128 visible ASCII characters, as a header carries it. */
    private static String checkedKey(String key) {
        if (key.isEmpty() || key.length() > 128 || key.chars().anyMatch(ch -> ch < 0x21 || ch > 0x7e)) {
            throw new IllegalArgumentException("An idempotency key is 1 to 128 visible ASCII characters.");
        }
        return key;
    }

    static String checkedPath(String path) {
        boolean bad = !path.startsWith("/") || path.startsWith("//")
                || path.chars().anyMatch(ch -> ch <= 0x20 || ch == 0x7f || ch == '?' || ch == '#' || ch == '\\' || ch == '@' || ch == '%' || ch > 0x7e);
        if (!bad) {
            for (String seg : path.split("/", -1)) {
                if (seg.equals(".") || seg.equals("..")) bad = true;
            }
        }
        if (bad) throw new IllegalArgumentException("\"" + path + "\" is not a path on the origin, such as /v2/sandboxes.");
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

    private static byte[] gunzip(byte[] raw) throws IOException {
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(raw))) {
            return in.readAllBytes();
        }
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
        private Duration requestTimeout;
        private int maxRetries = 3;

        private Builder() {}

        /** A project key. Default: HEAVEN_API_KEY. */
        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        /** The deployment. Default: HEAVEN_DOMAIN, or heaven.dev. */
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
         * How long to wait for one answer, before any wait that the request
         * asks for. Default 90 seconds for sandbox files and 60 seconds
         * otherwise.
         */
        public Builder requestTimeout(Duration d) {
            this.requestTimeout = d;
            return this;
        }

        /**
         * How many more times a request is sent when Heaven is busy or
         * restarting, or when the connection is lost. Default 3. 0 sends each
         * once.
         */
        public Builder maxRetries(int n) {
            this.maxRetries = n;
            return this;
        }

        public Heaven build() {
            return new Heaven(this, System.getenv());
        }
    }
}
