package dev.heaven.sdk;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

/** Project sandboxes. Every mutation has an idempotency key. */
public final class Sandboxes {
    static final String PATH = "/v1/sandboxes";
    static final String TICKETS = "/v1/sandbox-tickets/";
    static final String PROJECT = "/v1/project/";
    static final String WALLET = "/v1/project/wallet";
    static final Duration DEFAULT_WAIT = Duration.ofMinutes(1);
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern FILES = Pattern.compile("/v1/sandboxes/[A-Za-z0-9_-]{1,64}/files");
    final Heaven client;

    Sandboxes(Heaven client) {
        this.client = client;
    }

    static String key(String value) {
        return value == null ? Heaven.newRequestId() : Heaven.checkedRequestId(value);
    }

    /** One path segment: 1 to 64 ASCII letters, digits, dashes or underscores. Refused before sending otherwise. */
    static String segment(String value, String what) {
        if (value == null || !SEGMENT.matcher(value).matches()) {
            throw new IllegalArgumentException(what + " must be 1 to 64 ASCII letters, digits, dashes or underscores.");
        }
        return value;
    }

    static String sandboxPath(String sandbox) {
        return PATH + "/" + segment(sandbox, "A sandbox ID or name");
    }

    static String ticketPath(String ticket) {
        return TICKETS + segment(ticket, "A ticket");
    }

    /** The raw file route, which answers bytes and uses the file timeout. */
    static boolean isFiles(String path) {
        return FILES.matcher(path).matches();
    }

    /** Routes that answer bare JSON and errors as {@code {"error","code"}}. */
    static boolean isProjectRoute(String path) {
        return path.equals("/v1/snapshots") || path.startsWith("/v1/snapshots/")
                || path.equals(PATH) || path.startsWith(PATH + "/") || path.startsWith(TICKETS)
                || path.equals(PROJECT) || path.equals(WALLET);
    }

    Map<String, Object> post(String path, Map<String, Object> fields, String requestId) {
        return client.call(Heaven.Call.change(path, fields, key(requestId))).dataMap();
    }

    Map<String, Object> delete(String path, String requestId) {
        return client.call(Heaven.Call.delete(path, key(requestId))).dataMap();
    }

    Map<String, Object> get(String path, Map<String, Object> query, Duration timeout, String pollId) {
        var call = Heaven.Call.read(path, query);
        if (timeout != null) call.timeout(timeout).retries(0);
        try {
            return client.call(call).dataMap();
        } catch (HeavenException e) {
            e.polling(pollId);
            throw e;
        }
    }

    static HeavenException failed(String kind, String message, String id) {
        return failed(kind, message, id, Map.of());
    }

    static HeavenException failed(String kind, String message, String id, Map<String, Object> status) {
        return new HeavenException(new ApiError(kind, message, null, id, null, null, null, status), 0, null, false);
    }

    Duration pause(long deadline, String id) {
        long left = deadline - System.nanoTime();
        try {
            if (left > 0) client.pause(Duration.ofNanos(Math.min(left, 250_000_000)));
        } catch (HeavenException e) {
            e.polling(id);
            throw e;
        }
        left = deadline - System.nanoTime();
        if (left <= 0) throw failed("timeout", "The local wait expired. Reconnect using " + id, id);
        return Duration.ofNanos(left);
    }

    /** Create a sandbox with default settings and wait for it to run. */
    public Sandbox create() {
        return createDetached(null, null, null, null).waitFor(DEFAULT_WAIT);
    }

    /** Create and wait for running. Optional fields can be null. */
    public Sandbox create(String name, String size, Integer seconds, Duration timeout) {
        return createDetached(name, size, seconds, null).waitFor(timeout);
    }

    /** Set outbound to "off" to disable outbound access for this sandbox. */
    public Sandbox create(String name, String size, Integer seconds, Duration timeout, String outbound) {
        return createDetached(name, size, seconds, null, outbound).waitFor(timeout);
    }

    /** Create in the background with the same wait semantics as create. */
    public CompletableFuture<Sandbox> createAsync(String name, String size, Integer seconds, Duration timeout) {
        return CompletableFuture.supplyAsync(() -> create(name, size, seconds, timeout));
    }

    /** Create in the background with an outbound restriction. */
    public CompletableFuture<Sandbox> createAsync(String name, String size, Integer seconds, Duration timeout, String outbound) {
        return CompletableFuture.supplyAsync(() -> create(name, size, seconds, timeout, outbound));
    }

    /** Return after acceptance. Store the ticket to reconnect later. */
    public Sandbox createDetached(String name, String size, Integer seconds, String requestId) {
        return createDetached(name, size, seconds, requestId, null, null, null);
    }

    /** Return after acceptance with a persistent outbound restriction. */
    public Sandbox createDetached(String name, String size, Integer seconds, String requestId, String outbound) {
        return createDetached(name, size, seconds, requestId, null, null, null, outbound);
    }

    /** Select an approved project template. Pass both identifiers from the same offer. */
    public Sandbox createDetached(String name, String size, Integer seconds, String requestId,
                                  Boolean nested, String template, String templateDigest) {
        return createDetached(name, size, seconds, requestId, nested, template, templateDigest, null);
    }

    /** Use an approved template and an outbound restriction together. */
    public Sandbox createDetached(String name, String size, Integer seconds, String requestId,
                                  Boolean nested, String template, String templateDigest, String outbound) {
        return createDetached(name, size, seconds, requestId, nested, template, templateDigest, outbound, null, null);
    }

    /** Set a quiet interval and choose files or memory for the initial run. */
    public Sandbox createDetached(String name, String size, Integer seconds, String requestId,
                                  Boolean nested, String template, String templateDigest, String outbound,
                                  Integer idleSeconds, String onIdle) {
        return createDetached(name, size, seconds, requestId, nested, template, templateDigest, outbound, idleSeconds, onIdle, null);
    }

    /** Set a lifetime compute budget in US microdollars. */
    public Sandbox createDetached(String name, String size, Integer seconds, String requestId,
                                  Boolean nested, String template, String templateDigest, String outbound, Long budgetMicros) {
        return createDetached(name, size, seconds, requestId, nested, template, templateDigest, outbound, null, null, budgetMicros);
    }

    public Sandbox createDetached(String name, String size, Integer seconds, String requestId,
                                  Boolean nested, String template, String templateDigest, String outbound,
                                  Integer idleSeconds, String onIdle, Long budgetMicros) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (idleSeconds != null) body.put("idle_seconds", idleSeconds);
        if (onIdle != null) body.put("on_idle", onIdle);
        if (budgetMicros != null) body.put("budget_micros", budgetMicros);
        if (outbound != null) body.put("outbound", outbound);
        if (name != null) body.put("name", name);
        if (size != null) body.put("size", size);
        if (nested != null) body.put("nested", nested);
        if (template != null) body.put("template", template);
        if (templateDigest != null) body.put("template_digest", templateDigest);
        if (seconds != null) body.put("seconds", seconds);
        return new Sandbox(this, post(PATH, body, requestId), Sandbox.Expect.RUNNING);
    }

    /** List available disk snapshots and expiration times in Unix nanoseconds. */
    public List<Map<String, Object>> snapshots() {
        return Fields.list(get("/v1/snapshots", Map.of(), null, null), "snapshots").stream()
                .map(Fields::map).toList();
    }

    /** Delete a snapshot. Its name stays reserved. */
    public Map<String, Object> deleteSnapshot(String name, String requestId) {
        String path = "/v1/snapshots/" + segment(name, "A snapshot name");
        return Fields.map(Fields.list(delete(path, requestId), "snapshots").get(0));
    }

    /** Queue a fresh boot from a named disk. */
    public Sandbox createFromSnapshotDetached(String snapshot, String name, Integer seconds, String requestId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("snapshot", segment(snapshot, "A snapshot name"));
        if (name != null) body.put("name", name);
        if (seconds != null) body.put("seconds", seconds);
        return new Sandbox(this, post(PATH, body, requestId), Sandbox.Expect.RUNNING);
    }

    /** Boot from a named disk and wait for the new sandbox. */
    public Sandbox createFromSnapshot(String snapshot) {
        return createFromSnapshotDetached(snapshot, null, null, null).waitFor(DEFAULT_WAIT);
    }

    /** Read a snapshot by name or stable ID. */
    public Sandbox connect(String sandbox) {
        return new Sandbox(this, get(sandboxPath(sandbox), Map.of(), null, null), null);
    }

    /** Reconnect by lifecycle ticket. */
    public Sandbox ticket(String ticket) {
        return new Sandbox(this, get(ticketPath(ticket), Map.of(), null, ticket), null);
    }

    /** List this project's sandbox snapshots. */
    public List<Sandbox> list() {
        return Fields.list(get(PATH, Map.of(), null, null), "sandboxes").stream()
                .map(data -> new Sandbox(this, Fields.map(data), null)).toList();
    }

    /** Read the project, role and actions selected by this key. */
    public Map<String, Object> project() {
        return get(PROJECT, Map.of(), null, null);
    }

    /** Read balances in microdollars. */
    public Map<String, Object> wallet() {
        return get(WALLET, Map.of(), null, null);
    }
}
