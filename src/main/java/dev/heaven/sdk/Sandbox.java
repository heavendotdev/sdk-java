package dev.heaven.sdk;

import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/** A sandbox snapshot. Try-with-resources destroys this sandbox on exit. */
public final class Sandbox implements AutoCloseable {
    final Sandboxes api;
    private final Map<String, Object> status;
    private final String expected;

    Sandbox(Sandboxes api, Map<String, Object> status, String expected) {
        this.api = api;
        this.status = Fields.frozen(status);
        this.expected = expected;
        Objects.requireNonNull(id(), "Missing sandbox ID");
        Objects.requireNonNull(phase(), "Missing sandbox phase");
    }

    /** Stable sandbox ID. */
    public String id() { return Fields.str(status, "sandbox"); }

    /** RFC 3339 creation time from list responses, or null if absent. */
    public String createdAt() { return Fields.str(status, "created_at"); }

    /** Lifecycle ticket for reconnecting. */
    public String ticket() { return Fields.str(status, "ticket"); }

    /** Current lifecycle phase. */
    public String phase() { return Fields.str(status, "phase"); }

    /** Whether this operation is still in progress. */
    public boolean pending() { return Boolean.TRUE.equals(status.get("pending")); }

    /** Full status, including any usage and checkpoint. */
    public Map<String, Object> status() { return status; }

    /** Poll this ticket. A timeout leaves accepted work alone. */
    public Sandbox waitFor(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        Sandbox box = this;
        while (box.pending()) {
            var data = api.get("", Map.of("ticket", ticket()), api.pause(deadline, ticket()));
            box = new Sandbox(api, data, expected);
        }
        if (expected == null) return box;
        boolean done = expected.equals("running") ? box.phase().equals("running")
                : box.phase().equals("closed") && expected.equals(box.status.get("outcome"));
        if (!done) {
            String reason = Fields.text(box.status, "reason");
            throw Sandboxes.failed("sandbox_failed", "Expected " + expected + ", got " + box.phase() + " " + reason, ticket());
        }
        return box;
    }

    /** Explicitly request cancellation of the lifecycle ticket. */
    public Sandbox cancel() {
        return new Sandbox(api, api.post("modify", Map.of("ticket", ticket(), "action", "cancel"), null), null);
    }

    /** Submit a suspension and return after acceptance. */
    public Sandbox suspendDetached(String requestId) {
        return new Sandbox(api, api.post("modify", Map.of("sandbox", id(), "action", "suspend"), requestId), "suspended");
    }

    /** Suspend with a checkpoint. */
    public Sandbox suspend() {
        return suspendDetached(null).waitFor(Sandboxes.DEFAULT_WAIT);
    }

    /** Resume with optional new size and lifetime. Return after acceptance. */
    public Sandbox resumeDetached(String size, Integer seconds, String requestId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("action", "resume");
        body.put("sandbox", id());
        if (size != null) body.put("size", size);
        if (seconds != null) body.put("seconds", seconds);
        return new Sandbox(api, api.post("modify", body, requestId), "running");
    }

    /** Resume and wait for running. */
    public Sandbox resume() {
        return resumeDetached(null, null, null).waitFor(Sandboxes.DEFAULT_WAIT);
    }

    /** Request permanent deletion and return after acceptance. */
    public Sandbox destroyDetached(String requestId) {
        return new Sandbox(api, api.post("delete", Map.of("sandbox", id()), requestId), "destroyed");
    }

    /** Permanently delete and wait for completion. */
    public Sandbox destroy() {
        return destroyDetached(null).waitFor(Sandboxes.DEFAULT_WAIT);
    }

    /** Destroy this sandbox on leaving a try-with-resources block. */
    @Override
    public void close() { destroy(); }

    /** Run a command and return its job immediately. */
    public SandboxJob execDetached(String command, String requestId) {
        String key = Sandboxes.key(requestId);
        return new SandboxJob(this, api.post("exec", Map.of("sandbox", id(), "command", command, "job", key), key));
    }

    /** Wait for a command to finish. */
    public SandboxJob exec(String command) {
        return execDetached(command, null).waitFor(Sandboxes.DEFAULT_WAIT);
    }

    /** Run a command asynchronously and wait in the background. */
    public CompletableFuture<SandboxJob> execAsync(String command, Duration timeout) {
        return CompletableFuture.supplyAsync(() -> execDetached(command, null).waitFor(timeout));
    }

    /** Read a command snapshot without running it again. */
    public SandboxJob result(String job) {
        return new SandboxJob(this, api.get("result", Map.of("sandbox", id(), "job", job), null));
    }

    /** A chunk of combined output and the next byte offset. */
    public record Logs(byte[] output, long next, boolean pending, Integer exitCode) {}

    /** Read logs. Continue at next while pending. */
    public Logs logs(String job, long offset) {
        var data = api.get("logs", Map.of("sandbox", id(), "job", job, "offset", offset), null);
        return new Logs(Base64.getDecoder().decode(Fields.text(data, "output")), Fields.number(data, "next", 0),
                Boolean.TRUE.equals(data.get("pending")), Fields.integerOrNull(data, "exit_code"));
    }

    /** Download the exact bytes at a guest path. */
    public byte[] readFile(String path) {
        return (byte[]) api.client.call(Heaven.Call.read(Sandboxes.PATH + "file", Map.of("sandbox", id(), "path", path))).data();
    }

    /** Upload a guest file and return its byte count. */
    public long writeFile(String path, byte[] bytes) {
        var call = Heaven.Call.upload(Sandboxes.PATH + "file", Map.of("sandbox", id(), "path", path), bytes, Heaven.newRequestId());
        return Fields.number(api.client.call(call).dataMap(), "bytes", 0);
    }

    /** Inspect charges and expiry for a saved sandbox. Pass null for the current save. */
    public Map<String, Object> storage(String save) {
        return api.get("storage", save == null ? Map.of("sandbox", id()) : Map.of("sandbox", id(), "save", save), null);
    }

    /** Quote an extension in seconds without applying it. */
    public Map<String, Object> quote(int seconds) {
        return api.post("quote", Map.of("sandbox", id(), "seconds", seconds), null);
    }

    /** Apply a reviewed storage quote by ID. Pass the same request ID on an exact retry. */
    public Map<String, Object> extend(String quote, String requestId) {
        return api.post("extend", Map.of("sandbox", id(), "quote", quote), requestId);
    }

    /** Publish a private preview. */
    public Map<String, Object> preview(int port) {
        return preview(port, "private", null);
    }

    /** Publish with explicit visibility. Lifetime in seconds is for links only. */
    public Map<String, Object> preview(int port, String visibility, Integer expiresIn) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sandbox", id());
        body.put("port", port);
        body.put("visibility", visibility);
        if (expiresIn != null) body.put("expires_in", expiresIn);
        return api.post("preview", body, null);
    }

    /** List active previews. */
    public List<Map<String, Object>> previews() {
        return Fields.list(api.get("preview", Map.of("sandbox", id()), null), "previews")
                .stream().map(Fields::map).toList();
    }

    /** Withdraw a preview if the revision matches. */
    public boolean withdraw(String name, long revision) {
        return Boolean.TRUE.equals(api.post("withdraw", Map.of("sandbox", id(), "name", name, "revision", revision), null)
                .get("withdrawn"));
    }
}
