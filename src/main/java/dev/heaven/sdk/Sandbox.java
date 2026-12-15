package dev.heaven.sdk;

import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/** A sandbox snapshot. Try-with-resources deletes this sandbox on exit. */
public final class Sandbox implements AutoCloseable {
    /** What a completed lifecycle ticket must show. A null field is not checked. */
    record Expect(String phase, String outcome, String persistence) {
        static final Expect RUNNING = new Expect("running", null, null);
        static final Expect STOPPED = new Expect("closed", "suspended", "files");
        static final Expect SUSPENDED = new Expect("closed", "suspended", "memory");
        static final Expect DELETED = new Expect("closed", "destroyed", null);

        boolean met(Map<String, Object> status) {
            return phase.equals(status.get("phase"))
                    && (outcome == null || outcome.equals(status.get("outcome")))
                    && (persistence == null || persistence.equals(status.get("persistence")));
        }

        static String describe(String phase, Object outcome, Object persistence) {
            return phase + (outcome == null ? "" : " " + outcome)
                    + (persistence == null ? "" : " with " + persistence + " persistence");
        }
    }

    final Sandboxes api;
    private final Map<String, Object> status;
    private final Expect expected;

    Sandbox(Sandboxes api, Map<String, Object> status, Expect expected) {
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

    /** What a saved sandbox keeps, {@code files} or {@code memory}, or null if absent. */
    public String persistence() { return Fields.str(status, "persistence"); }

    /** Whether this operation is still in progress. */
    public boolean pending() { return Boolean.TRUE.equals(status.get("pending")); }

    /** Full status, including any usage and checkpoint. */
    public Map<String, Object> status() { return status; }

    /**
     * Poll this ticket by ID. A timeout leaves accepted work alone. A completed
     * ticket that is not what the change asked for throws {@code sandbox_failed}
     * with the ticket in {@code operationId()} and the final status in
     * {@code error().raw()}.
     */
    public Sandbox waitFor(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        Sandbox box = this;
        while (box.pending()) {
            var data = api.get(Sandboxes.ticketPath(ticket()), Map.of(), api.pause(deadline, ticket()), ticket());
            box = new Sandbox(api, data, expected);
        }
        if (expected == null || expected.met(box.status)) return box;
        String reason = Fields.text(box.status, "reason");
        throw Sandboxes.failed("sandbox_failed", "Expected "
                + Expect.describe(expected.phase(), expected.outcome(), expected.persistence()) + ", got "
                + Expect.describe(box.phase(), box.status.get("outcome"), box.status.get("persistence"))
                + " for ticket " + ticket() + (reason.isEmpty() ? "" : ": " + reason), ticket(), box.status);
    }

    /** Explicitly request cancellation of the queued lifecycle ticket. */
    public Sandbox cancel() {
        return new Sandbox(api, api.post(Sandboxes.ticketPath(ticket()) + "/cancel", new LinkedHashMap<>(), null), null);
    }

    String route(String suffix) {
        return Sandboxes.sandboxPath(id()) + suffix;
    }

    String jobRoute(String job) {
        return route("/jobs/" + Sandboxes.segment(job, "A job ID"));
    }

    private Sandbox change(String action, String size, Integer seconds, String requestId, Expect expect) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (size != null) body.put("size", size);
        if (seconds != null) body.put("seconds", seconds);
        return new Sandbox(api, api.post(route("/" + action), body, requestId), expect);
    }

    /** Start an independent copy of this stopped disk, including saved credentials. */
    public Sandbox fork() {
        return forkDetached(null, null, null).waitFor(Sandboxes.DEFAULT_WAIT);
    }

    /** Fork and wait up to the timeout for the child to be running. */
    public Sandbox fork(String name, Integer seconds, Duration timeout) {
        return forkDetached(name, seconds, null).waitFor(timeout);
    }

    /** Name this verified disk save, including any credentials stored on disk. */
    public Map<String, Object> snapshot(String name, String requestId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("snapshot", Sandboxes.segment(name, "A snapshot name"));
        if (ticket() != null && !ticket().isEmpty()) body.put("source_ticket", ticket());
        return Fields.map(Fields.list(api.post(route("/snapshots"), body, requestId), "snapshots").get(0));
    }

    /** Fork the stopped generation identified by this handle and return its child ticket. */
    public Sandbox forkDetached(String name, Integer seconds, String requestId) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (name != null) body.put("name", name);
        if (seconds != null) body.put("seconds", seconds);
        if (ticket() != null && !ticket().isEmpty()) body.put("source_ticket", ticket());
        return new Sandbox(api, api.post(route("/fork"), body, requestId), Expect.RUNNING);
    }

    /** Stop and keep files only. Return after acceptance. */
    public Sandbox stopDetached(String requestId) {
        return change("stop", null, null, requestId, Expect.STOPPED);
    }

    /** Stop and wait until the files are saved. */
    public Sandbox stop() {
        return stop(Sandboxes.DEFAULT_WAIT);
    }

    /** Stop and wait up to the timeout. */
    public Sandbox stop(Duration timeout) {
        return stopDetached(null).waitFor(timeout);
    }

    /** Suspend with a memory checkpoint. Return after acceptance. */
    public Sandbox suspendDetached(String requestId) {
        return change("suspend", null, null, requestId, Expect.SUSPENDED);
    }

    /** Suspend with a memory checkpoint and wait until it is saved. */
    public Sandbox suspend() {
        return suspend(Sandboxes.DEFAULT_WAIT);
    }

    /** Suspend and wait up to the timeout. */
    public Sandbox suspend(Duration timeout) {
        return suspendDetached(null).waitFor(timeout);
    }

    /** Start a stopped sandbox with the original size and an optional lifetime. Return after acceptance. */
    public Sandbox startDetached(String size, Integer seconds, String requestId) {
        return change("start", size, seconds, requestId, Expect.RUNNING);
    }

    /** Start and wait for running. */
    public Sandbox start() {
        return start(null, null, Sandboxes.DEFAULT_WAIT);
    }

    /** Start with the original size and an optional lifetime and wait up to the timeout. */
    public Sandbox start(String size, Integer seconds, Duration timeout) {
        return startDetached(size, seconds, null).waitFor(timeout);
    }

    /** Resume a suspended sandbox with the original size and an optional lifetime. Return after acceptance. */
    public Sandbox resumeDetached(String size, Integer seconds, String requestId) {
        return change("resume", size, seconds, requestId, Expect.RUNNING);
    }

    /** Resume and wait for running. */
    public Sandbox resume() {
        return resume(null, null, Sandboxes.DEFAULT_WAIT);
    }

    /** Resume with the original size and an optional lifetime and wait up to the timeout. */
    public Sandbox resume(String size, Integer seconds, Duration timeout) {
        return resumeDetached(size, seconds, null).waitFor(timeout);
    }

    /** Request permanent deletion and return after acceptance. */
    public Sandbox deleteDetached(String requestId) {
        return new Sandbox(api, api.delete(route(""), requestId), Expect.DELETED);
    }

    /** Permanently delete and wait for completion. */
    public Sandbox delete() {
        return delete(Sandboxes.DEFAULT_WAIT);
    }

    /** Permanently delete and wait up to the timeout. */
    public Sandbox delete(Duration timeout) {
        return deleteDetached(null).waitFor(timeout);
    }

    /** The same as {@link #deleteDetached(String)}. */
    public Sandbox destroyDetached(String requestId) {
        return deleteDetached(requestId);
    }

    /** The same as {@link #delete()}. */
    public Sandbox destroy() {
        return delete();
    }

    /** Delete this sandbox on leaving a try-with-resources block. */
    @Override
    public void close() { delete(); }

    /** Run a command and return its job immediately. The request ID is the job ID. */
    public SandboxJob execDetached(String command, String requestId) {
        Objects.requireNonNull(command, "command");
        String key = Sandboxes.segment(Sandboxes.key(requestId), "A job ID");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("command", command);
        body.put("job", key);
        return new SandboxJob(this, api.post(route("/exec"), body, key));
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
        return new SandboxJob(this, api.get(jobRoute(job), Map.of(), null, job));
    }

    /** A chunk of combined output and the next byte offset. */
    public record Logs(byte[] output, long next, boolean pending, Integer exitCode) {}

    /** Read logs. Continue at next while pending. */
    public Logs logs(String job, long offset) {
        var data = api.get(jobRoute(job) + "/logs", Map.of("offset", offset), null, job);
        return new Logs(Base64.getDecoder().decode(Fields.text(data, "output")), Fields.number(data, "next", 0),
                Boolean.TRUE.equals(data.get("pending")), Fields.integerOrNull(data, "exit_code"));
    }

    /** Send one transfer step. Keep the ticket returned by start. Chunks are at most
     * 512 KiB. Commit with the completed file's SHA-256 digest. */
    public Map<String, Object> transfer(Map<String, Object> step, String ticket, byte[] data) {
        var body = new LinkedHashMap<String, Object>();
        body.put("transfer", step);
        if (ticket != null) body.put("ticket", ticket);
        if (data != null) {
            if (data.length > 512 * 1024) throw new IllegalArgumentException("Transfer chunk exceeds 512 KiB");
            body.put("data", Base64.getEncoder().encodeToString(data));
        }
        var result = new LinkedHashMap<>(api.post(route("/transfer"), body, null));
        if (result.get("data") instanceof String raw) result.put("data", Base64.getDecoder().decode(raw));
        return result;
    }

    /** Download the exact bytes at a guest path. */
    public byte[] readFile(String path) {
        return (byte[]) api.client.call(Heaven.Call.read(route("/files"), Map.of("path", path))).data();
    }

    /** Upload a guest file and return its byte count. */
    public long writeFile(String path, byte[] bytes) {
        var call = Heaven.Call.upload(route("/files"), Map.of("path", path), bytes, Heaven.newRequestId());
        return Fields.number(api.client.call(call).dataMap(), "bytes", 0);
    }

    /** Inspect charges and expiry for a saved sandbox. Pass null for the current save. */
    public Map<String, Object> storage(String save) {
        return api.get(route("/storage"), save == null ? Map.of() : Map.of("save", save), null, null);
    }

    /** Quote an extension in seconds without applying it. */
    public Map<String, Object> quote(int seconds) {
        return api.post(route("/storage/quote"), Map.of("seconds", seconds), null);
    }

    /** Apply a reviewed storage quote by ID. Pass the same request ID on an exact retry. */
    public Map<String, Object> extend(String quote, String requestId) {
        return api.post(route("/storage/extend"), Map.of("quote", quote), requestId);
    }

    /** Publish a private preview. */
    public Map<String, Object> preview(int port) {
        return preview(port, "private", null);
    }

    /** Publish with explicit visibility. Lifetime in seconds is for links only. */
    public Map<String, Object> preview(int port, String visibility, Integer expiresIn) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("port", port);
        body.put("visibility", visibility);
        if (expiresIn != null) body.put("expires_in", expiresIn);
        return api.post(route("/previews"), body, null);
    }

    /** List active previews. */
    public List<Map<String, Object>> previews() {
        return Fields.list(api.get(route("/previews"), Map.of(), null, null), "previews")
                .stream().map(Fields::map).toList();
    }

    /** Withdraw a preview if the revision matches. */
    public boolean withdraw(String name, long revision) {
        return Boolean.TRUE.equals(api.post(route("/previews/withdraw"), Map.of("name", name, "revision", revision), null)
                .get("withdrawn"));
    }
}
