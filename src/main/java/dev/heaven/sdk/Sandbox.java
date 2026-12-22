package dev.heaven.sdk;

import java.net.URI;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * A sandbox as it was when it was read. Every change returns a new one.
 * Try-with-resources deletes the sandbox at the end of the block.
 */
public final class Sandbox implements AutoCloseable {
    /** States that Heaven itself is about to change. */
    private static final Set<String> WAITING = Set.of("queued", "starting", "pausing", "stopping", "deleting");
    private static final int MAX_CHUNK = 512 * 1024;

    final Sandboxes api;
    private final Map<String, Object> status;
    private final String goal;

    Sandbox(Sandboxes api, Map<String, Object> status, String goal) {
        this.api = api;
        this.status = Fields.frozen(status);
        this.goal = goal;
    }

    /** The ID, which never changes. */
    public String id() { return Fields.str(status, "sandbox"); }

    /** The name. A deleted sandbox's name can be used again. */
    public String name() { return Fields.str(status, "name"); }

    /**
     * queued, starting, running, pausing, stopping, deleting, paused, stopped,
     * deleted or failed.
     */
    public String state() { return Fields.str(status, "state"); }

    /** Why it is in this state, if you did not ask for that, or null. */
    public SandboxReason reason() { return SandboxReason.from(status); }

    /** The current or last run. Each create, start, resume or fork begins a new one. */
    public String run() { return Fields.str(status, "run"); }

    /** The names and values that were set when it was created. */
    public Map<String, Object> labels() { return Fields.map(status, "labels"); }

    /** An RFC 3339 time. */
    public String createdAt() { return Fields.str(status, "created_at"); }

    /** The whole answer of the API, with the price, the times and the size. */
    public Map<String, Object> status() { return status; }

    boolean waiting() { return WAITING.contains(state()); }

    /** Wait for up to 5 minutes until the change that returned this sandbox is done. */
    public Sandbox waitFor() {
        return waitFor(Sandboxes.DEFAULT_WAIT);
    }

    /**
     * Wait until the change that returned this sandbox is done. Throws
     * {@link SandboxFailedException} if it ended in another way, and
     * {@link SandboxTimeoutException} after {@code timeout}. Neither stops the
     * work.
     */
    public Sandbox waitFor(Duration timeout) {
        return follow(api.new Wait(timeout, null));
    }

    private Sandbox follow(Sandboxes.Wait wait) {
        Sandbox box = this;
        try {
            while (box.waiting()) {
                var seen = box;
                wait.late = () -> new SandboxTimeoutException(seen, null);
                box = new Sandbox(api, wait.read(Sandboxes.runPath(run())), goal);
            }
        } catch (HeavenException e) {
            e.about(run(), null);
            throw e;
        }
        // A sandbox that never started left nothing to delete.
        boolean gone = "deleted".equals(goal) && "failed".equals(box.state());
        if (goal == null || goal.equals(box.state()) || gone) return box;
        throw new SandboxFailedException(box, goal);
    }

    private String path(String tail) {
        return Sandboxes.sandboxPath(id()) + tail;
    }

    String jobPath(String job) {
        return path("/jobs/" + Sandboxes.segment(job));
    }

    private Sandbox change(String action, String goal, SandboxOptions options, String... allowed) {
        var box = new Sandbox(api, api.post(path("/" + action), options.only(allowed), options.idempotencyKey), goal);
        return options.wait ? box.waitFor(options.timeoutOr(Sandboxes.DEFAULT_WAIT)) : box;
    }

    /** Start a stopped sandbox from its files. */
    public Sandbox start() {
        return start(new SandboxOptions());
    }

    /**
     * Start a stopped sandbox from its files. Takes {@code stopAfterSeconds},
     * and {@code discardMemory} to start a paused one from its files too.
     */
    public Sandbox start(SandboxOptions options) {
        return change("start", "running", options, "stop_after_seconds", "discard_memory");
    }

    /** Stop the sandbox and keep its files. Its programs end, and so does the charge. */
    public Sandbox stop() {
        return stop(new SandboxOptions());
    }

    /** Stop the sandbox and keep its files. */
    public Sandbox stop(SandboxOptions options) {
        return change("stop", "stopped", options);
    }

    /**
     * Keep the sandbox's memory, programs and files, and end the charge. A
     * nested sandbox can only stop.
     */
    public Sandbox pause() {
        return pause(new SandboxOptions());
    }

    /** Keep the sandbox's memory, programs and files, and end the charge. */
    public Sandbox pause(SandboxOptions options) {
        return change("pause", "paused", options);
    }

    /** Continue a paused sandbox where it left off. */
    public Sandbox resume() {
        return resume(new SandboxOptions());
    }

    /** Continue a paused sandbox where it left off. Takes {@code stopAfterSeconds}. */
    public Sandbox resume(SandboxOptions options) {
        return change("resume", "running", options, "stop_after_seconds");
    }

    /**
     * Change when this sandbox pauses or stops by itself, at any time. Takes
     * {@code idleTimeoutSeconds}, which stays with the sandbox, and
     * {@code stopAfterSeconds}, which counts from the start of the run and
     * holds for that run. What you leave out stays as it is. 0 turns that one
     * off.
     */
    public Sandbox update(SandboxOptions options) {
        var call = new Heaven.Call("PATCH", path(""));
        call.body = options.only("idle_timeout_seconds", "stop_after_seconds");
        if (options.idempotencyKey != null) call.key(options.idempotencyKey);
        return new Sandbox(api, Fields.map(api.client.send(call)), null);
    }

    /**
     * Start a new sandbox from the files of this stopped one, including any
     * credentials on its disk.
     */
    public Sandbox fork() {
        return fork(new SandboxOptions());
    }

    /**
     * Start a new sandbox from the files of this stopped one. Takes
     * {@code name} and {@code stopAfterSeconds}. Like
     * {@link Sandboxes#create(SandboxOptions)}, it leaves nothing behind when
     * it fails.
     */
    public Sandbox fork(SandboxOptions options) {
        var fields = options.only("name", "stop_after_seconds");
        fields.put("source_run", run());
        return api.begin(path("/fork"), fields, options);
    }

    /** Cancel this start while it is queued. A sandbox with a save keeps it. */
    public Sandbox cancel() {
        return new Sandbox(api, api.post(Sandboxes.runPath(run()) + "/cancel", Map.of(), null), null);
    }

    /** Delete the sandbox with its files, memory and command output. This cannot be undone. */
    public Sandbox delete() {
        return delete(new SandboxOptions());
    }

    /** Delete the sandbox with its files, memory and command output. This cannot be undone. */
    public Sandbox delete(SandboxOptions options) {
        options.only();
        var wait = api.new Wait(options.timeoutOr(Sandboxes.DEFAULT_WAIT), null);
        var call = new Heaven.Call("DELETE", path(""));
        if (options.idempotencyKey != null) call.key(options.idempotencyKey);
        if (options.wait) call.hold = wait.begin();
        if (call.hold > 0) call.query = Map.of("wait_seconds", call.hold);
        var box = new Sandbox(api, Fields.map(api.client.send(call)), "deleted");
        return options.wait ? box.follow(wait) : box;
    }

    /**
     * Delete the sandbox at the end of a try-with-resources block. When your
     * thread was interrupted, the delete is sent but not waited for.
     */
    @Override
    public void close() { discard(true); }

    /** Delete it, also when the thread was interrupted. An interrupt would otherwise end the request. */
    void discard(boolean wait) {
        boolean interrupted = Thread.interrupted();
        try {
            delete(new SandboxOptions().wait(wait && !interrupted));
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** Give the disk of this stopped or paused sandbox a name. Waits for up to 5 minutes. */
    public Map<String, Object> snapshot(String name) {
        return snapshot(name, new SandboxOptions());
    }

    /**
     * Give the disk of this stopped or paused sandbox a name, to start new
     * sandboxes from. It includes any credentials on the disk. This waits for
     * the save to be copied.
     */
    public Map<String, Object> snapshot(String name, SandboxOptions options) {
        options.only();
        var wait = api.new Wait(options.timeoutOr(Sandboxes.DEFAULT_WAIT), null);
        var source = follow(wait);
        wait.late = () -> new SandboxTimeoutException(source, null);
        var body = new LinkedHashMap<String, Object>();
        body.put("snapshot", name);
        body.put("source_run", source.run());
        var call = new Heaven.Call("POST", path("/snapshots"));
        if (options.idempotencyKey != null) call.key(options.idempotencyKey);
        call.body = body;
        call.wait = wait;
        while (true) {
            try {
                return Fields.map(api.client.send(call));
            } catch (HeavenException e) {
                if (!e.code().equals("snapshot_uploading")) throw e;
                Integer asked = e.retryAfterSeconds();
                api.client.pause(wait.atMost(Duration.ofSeconds(asked == null ? 1 : asked)), call.key);
            }
        }
    }

    /**
     * Run a shell command as root and wait until it ends, however long that
     * takes. Its exit code is in the result, whatever it is.
     */
    public SandboxJob exec(String command) {
        return exec(command, new SandboxOptions());
    }

    /**
     * Run a shell command as root. {@code timeout} only ends the wait. With
     * {@code wait(false)} this returns as soon as the command has started. The
     * idempotency key becomes the ID of the command.
     */
    public SandboxJob exec(String command, SandboxOptions options) {
        options.only();
        var wait = api.new Wait(options.timeout, null);
        var call = new Heaven.Call("POST", path("/exec"));
        if (options.idempotencyKey != null) call.key(Sandboxes.segment(options.idempotencyKey));
        var body = new LinkedHashMap<String, Object>();
        body.put("command", Objects.requireNonNull(command, "command"));
        if (options.wait) call.hold = wait.begin();
        if (call.hold > 0) body.put("wait_seconds", call.hold);
        call.body = body;
        var job = new SandboxJob(this, Fields.map(api.client.send(call)));
        return options.wait ? job.follow(wait) : job;
    }

    /** Read a command by its ID. This never runs it again. */
    public SandboxJob result(String job) {
        return readJob(jobPath(job), Map.of(), job);
    }

    /**
     * Read only what a command printed after {@code after}, which is the
     * {@link SandboxJob#next()} of an earlier read. Null reads from the start.
     */
    public SandboxJob logs(String job, String after) {
        return readJob(jobPath(job) + "/logs", after == null ? Map.of() : Map.of("after", after), job);
    }

    private SandboxJob readJob(String path, Map<String, Object> query, String job) {
        try {
            return new SandboxJob(this, api.client.request("GET", path, query, null));
        } catch (HeavenException e) {
            e.about(null, job);
            throw e;
        }
    }

    /** Read a file of up to 1 MiB. */
    public byte[] readFile(String path) {
        var call = new Heaven.Call("GET", path("/files"));
        call.query = Map.of("path", path);
        return (byte[]) api.client.send(call);
    }

    /** Write a file of up to 1 MiB and return its size in bytes. */
    public long writeFile(String path, byte[] bytes) {
        var call = new Heaven.Call("POST", path("/files"));
        call.query = Map.of("path", path);
        call.content = bytes;
        return Fields.longOrNull(Fields.map(api.client.send(call)), "bytes");
    }

    /**
     * Send one step of a transfer under /work. Pass the {@code run} that the
     * start step returned to every later step. A chunk has up to 512 KiB.
     * Commit with the SHA-256 digest of the whole file. {@code run} and
     * {@code data} can be null.
     */
    public Map<String, Object> transfer(Map<String, Object> step, String run, byte[] data) {
        var body = new LinkedHashMap<String, Object>();
        body.put("transfer", step);
        if (run != null) body.put("run", run);
        if (data != null) {
            if (data.length > MAX_CHUNK) throw new IllegalArgumentException("A chunk has up to 512 KiB.");
            body.put("data", Base64.getEncoder().encodeToString(data));
        }
        var result = new LinkedHashMap<>(api.post(path("/transfer"), body, null));
        if (result.get("data") instanceof String raw) result.put("data", Base64.getDecoder().decode(raw));
        return result;
    }

    /** Read the size and time of the sandbox's save. */
    public Map<String, Object> storage() {
        return api.read(path("/storage"));
    }

    /** Get a web address for a port that only people in the project can open. */
    public Map<String, Object> preview(int port) {
        return preview(port, "private", null);
    }

    /**
     * Get a web address for a port. {@code visibility} is private, link or
     * public. {@code expiresInSeconds} is for a link, and can be null.
     * {@code url} is for a browser. {@code origin} is the app's own address,
     * for a program that sends the header Heaven-Api-Key.
     */
    public Map<String, Object> preview(int port, String visibility, Integer expiresInSeconds) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("port", port);
        body.put("visibility", visibility);
        if (expiresInSeconds != null) body.put("expires_in_seconds", expiresInSeconds);
        return withOrigin(api.post(path("/previews"), body, null));
    }

    /** List the sandbox's web previews. */
    public List<Map<String, Object>> previews() {
        return Fields.list(api.read(path("/previews")), "previews").stream().map(Fields::map).map(Sandbox::withOrigin).toList();
    }

    /** Cut the app's own address out of {@code url} if the answer lacks it. */
    private static Map<String, Object> withOrigin(Map<String, Object> preview) {
        if (preview.get("origin") != null || !(preview.get("url") instanceof String url)) return preview;
        URI address = URI.create(url);
        String host = address.getAuthority();
        if ("private".equals(preview.get("visibility"))) {
            host = address.getQuery() == null ? null : Stream.of(address.getQuery().split("&"))
                    .filter(part -> part.startsWith("host=")).map(part -> part.substring(5)).findFirst().orElse(null);
        }
        if (host == null || host.isEmpty()) return preview;
        Map<String, Object> out = new LinkedHashMap<>(preview);
        out.put("origin", "https://" + host);
        return out;
    }

    /** Close a web preview, if {@code revision} is still its current one. */
    public boolean withdraw(String name, long revision) {
        return Boolean.TRUE.equals(api.post(path("/previews/withdraw"), Map.of("name", name, "revision", revision), null)
                .get("withdrawn"));
    }

    @Override
    public String toString() {
        return "Sandbox{id=" + id() + ", name=" + name() + ", state=" + state() + "}";
    }
}
