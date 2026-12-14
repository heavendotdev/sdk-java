package dev.heaven.sdk;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Project sandboxes. Every mutation has an idempotency key. */
public final class Sandboxes {
    static final String PATH = "/v1/sandbox/";
    static final Duration DEFAULT_WAIT = Duration.ofMinutes(1);
    final Heaven client;

    Sandboxes(Heaven client) {
        this.client = client;
    }

    static String key(String value) {
        return value == null ? Heaven.newRequestId() : Heaven.checkedRequestId(value);
    }

    Map<String, Object> post(String path, Map<String, Object> fields, String requestId) {
        return client.call(Heaven.Call.change(PATH + path, fields, key(requestId))).dataMap();
    }

    Map<String, Object> get(String path, Map<String, Object> query, Duration timeout) {
        var call = Heaven.Call.read(PATH + path, query);
        if (timeout != null) call.timeout(timeout).retries(0);
        try {
            return client.call(call).dataMap();
        } catch (HeavenException e) {
            e.polling(Fields.str(query, query.containsKey("ticket") ? "ticket" : "job"));
            throw e;
        }
    }

    static HeavenException failed(String kind, String message, String id) {
        return new HeavenException(new ApiError(kind, message, null, id, null, null, null, Map.of()), 0, null, false);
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

    /** Create in the background with the same wait semantics as create. */
    public CompletableFuture<Sandbox> createAsync(String name, String size, Integer seconds, Duration timeout) {
        return CompletableFuture.supplyAsync(() -> create(name, size, seconds, timeout));
    }

    /** Return after acceptance. Store the ticket to reconnect later. */
    public Sandbox createDetached(String name, String size, Integer seconds, String requestId) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (name != null) body.put("name", name);
        if (size != null) body.put("size", size);
        if (seconds != null) body.put("seconds", seconds);
        return new Sandbox(this, post("create", body, requestId), "running");
    }

    /** Read a snapshot by name or stable ID. */
    public Sandbox connect(String sandbox) {
        return new Sandbox(this, get("", Map.of("sandbox", sandbox), null), null);
    }

    /** Reconnect by lifecycle ticket. */
    public Sandbox ticket(String ticket) {
        return new Sandbox(this, get("", Map.of("ticket", ticket), null), null);
    }

    /** List this project's sandbox snapshots. */
    public List<Sandbox> list() {
        return Fields.list(get("", Map.of(), null), "sandboxes").stream()
                .map(data -> new Sandbox(this, Fields.map(data), null)).toList();
    }

    /** Read the project, role and actions selected by this key. */
    public Map<String, Object> project() {
        return client.call(Heaven.Call.read("/v1/project/", Map.of())).dataMap();
    }

    /** Read balances in microdollars. */
    public Map<String, Object> wallet() {
        return get("wallet", Map.of(), null);
    }
}
