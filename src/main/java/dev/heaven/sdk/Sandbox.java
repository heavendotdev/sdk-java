package dev.heaven.sdk;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A sandbox as it was when it was read. Every change returns a new one.
 * Try-with-resources deletes the sandbox at the end of the block.
 */
public final class Sandbox implements AutoCloseable {
    private static final int MAX_CHUNK = 512 * 1024;
    /**
     * How long the request that starts a command may wait for its end, in
     * seconds. Most commands take one request. What takes longer is read by
     * its ID, which no lost answer can repeat.
     */
    private static final int FIRST = 1;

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

    /**
     * Why it is in this state, if you did not ask for that, or null. While it
     * runs, {@code restarted_inside} means that it restarted from the inside
     * (see {@link #restartedAt()}), {@code not_responding} that it hangs, and
     * {@code node_not_responding} that the node it runs on does not answer:
     * it may still run, and only the time that the node confirms is charged.
     * None of them ends a wait or makes the SDK send a change again.
     */
    public SandboxReason reason() { return SandboxReason.from(status); }

    /**
     * The current or last run. Each create, start, resume or fork begins a new
     * one. It is null for a sandbox that you looked up while it was queued
     * and had none yet.
     */
    public String run() { return Fields.str(status, "run"); }

    /** The names and values that were set when it was created. */
    public Map<String, Object> labels() { return Fields.map(status, "labels"); }

    /** An RFC 3339 time. */
    public String createdAt() { return Fields.str(status, "created_at"); }

    /**
     * When it last restarted from the inside during this run, such as with
     * {@code reboot} or a kernel crash, as an RFC 3339 time, or null. The
     * programs it ran before then have ended and its files are kept. The run
     * and its charge go on. A pause and resume is no restart, and a new run
     * begins without one. Null also when Heaven is older than this field, so
     * it means that no restart is known.
     */
    public String restartedAt() { return Fields.str(status, "restarted_at"); }

    /** The whole answer of the API, with the price, the times and the size. */
    public Map<String, Object> status() { return status; }

    boolean waiting() { return Contract.SANDBOX_WAITING.contains(state()); }

    /** Wait for up to 5 minutes until the change that returned this sandbox is done. */
    public Sandbox waitFor() {
        return waitFor(Sandboxes.DEFAULT_WAIT);
    }

    /**
     * Wait until the change that returned this sandbox is done. Throws
     * {@link SandboxFailedException} if it ended in another way, and
     * {@link SandboxTimeoutException} after {@code timeout}. Neither stops the
     * work. When Heaven cannot be reached for a while, the wait goes on for up
     * to 5 minutes, within the timeout.
     *
     * <p>This follows one {@link #run()}. For a sandbox that you looked up
     * before it had one, that is the first run that Heaven names.
     */
    public Sandbox waitFor(Duration timeout) {
        return follow(api.new Wait(timeout, null));
    }

    Sandbox follow(Sandboxes.Wait wait) {
        Sandbox box = this;
        String run = run();
        try {
            while (true) {
                wait.saw(box);
                if (!box.waiting()) break;
                // Heaven names the run of each start that it accepts. Only a sandbox that was looked up can have none yet.
                if (run == null && goal != null) throw HeavenException.unusable("which run of the sandbox to wait for");
                var seen = box;
                String known = run;
                wait.late = () -> new SandboxTimeoutException(seen, null);
                box = new Sandbox(api, wait.read(fields -> known == null ? Contract.statusRequest(id(), fields) : Contract.runRequest(known, fields)), goal);
                if (run == null) run = box.run(); // From here on it is this one, also if another run begins.
            }
        } catch (HeavenException e) {
            e.about(run, null);
            throw e;
        }
        // A sandbox that never started left nothing to delete.
        boolean gone = "deleted".equals(goal) && "failed".equals(box.state());
        if (goal == null || goal.equals(box.state()) || gone) return box;
        throw new SandboxFailedException(box, goal);
    }

    private Sandbox change(BiFunction<String, Map<String, Object>, Contract.Request> request, String[] takes, String goal, SandboxOptions options) {
        var box = new Sandbox(api, api.client.send(request.apply(id(), options.only(takes)), options.idempotencyKey), goal);
        return options.wait ? box.waitFor(options.timeoutOr(Sandboxes.DEFAULT_WAIT)) : box;
    }

    /** Start a stopped sandbox from its files. */
    public Sandbox start() {
        return start(new SandboxOptions());
    }

    /**
     * Start a stopped sandbox from its files. Takes {@code stopAfterSeconds},
     * {@code idleTimeoutSeconds}, {@code queueTimeoutSeconds}, and
     * {@code discardMemory} to start a paused one from its files too.
     */
    public Sandbox start(SandboxOptions options) {
        return change(Contract::startRequest, Contract.START_FIELDS, "running", options);
    }

    /** Stop the sandbox and keep its files. Its programs end, and so does the charge. */
    public Sandbox stop() {
        return stop(new SandboxOptions());
    }

    /** Stop the sandbox and keep its files. */
    public Sandbox stop(SandboxOptions options) {
        return change(Contract::stopRequest, Contract.STOP_FIELDS, "stopped", options);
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
        return change(Contract::pauseRequest, Contract.PAUSE_FIELDS, "paused", options);
    }

    /** Continue a paused sandbox where it left off. */
    public Sandbox resume() {
        return resume(new SandboxOptions());
    }

    /**
     * Continue a paused sandbox where it left off. Takes
     * {@code stopAfterSeconds}, {@code idleTimeoutSeconds} and
     * {@code queueTimeoutSeconds}.
     */
    public Sandbox resume(SandboxOptions options) {
        return change(Contract::resumeRequest, Contract.RESUME_FIELDS, "running", options);
    }

    /**
     * Change this sandbox's labels, or when it pauses or stops by itself, at
     * any time. Takes {@code idleTimeoutSeconds}, which stays with the sandbox,
     * and {@code stopAfterSeconds}, which counts from the start of the run and
     * holds for that run. 0 turns that one off. It also takes {@code labels}: a
     * value sets that label and {@code ""} removes it. What you leave out stays
     * as it is.
     */
    public Sandbox update(SandboxOptions options) {
        return new Sandbox(api, api.client.send(Contract.updateRequest(id(), options.only(Contract.UPDATE_FIELDS)), options.idempotencyKey), null);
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
     * {@code name}, {@code stopAfterSeconds}, {@code idleTimeoutSeconds},
     * {@code queueTimeoutSeconds}, {@code labels} and {@code copyLabels}. It
     * keeps this one's idle timeout unless you set another. It has no labels
     * unless you give it some or copy this one's:
     *
     * <pre>{@code
     * var copy = stopped.fork(new SandboxOptions().copyLabels(true).labels(Map.of("stage", "review", "team", "")));
     * }</pre>
     *
     * <p>When it fails, it deletes the new sandbox in the same cases as
     * {@link Sandboxes#create(SandboxOptions)}, and never this one.
     */
    public Sandbox fork(SandboxOptions options) {
        var fields = options.only(Contract.FORK_FIELDS);
        fields.put("source_run", run());
        return api.begin(Contract.forkRequest(id(), fields), options);
    }

    /** Cancel this start while it is queued. A sandbox with a save keeps it. */
    public Sandbox cancel() {
        return cancel(new SandboxOptions());
    }

    /** Cancel this start while it is queued. Takes only {@code idempotencyKey}. */
    public Sandbox cancel(SandboxOptions options) {
        options.only();
        return new Sandbox(api, api.client.send(Contract.cancelRequest(run()), options.idempotencyKey), null);
    }

    /** Delete the sandbox with its files, memory and command output. This cannot be undone. */
    public Sandbox delete() {
        return delete(new SandboxOptions());
    }

    /** Delete the sandbox with its files, memory and command output. This cannot be undone. */
    public Sandbox delete(SandboxOptions options) {
        options.only();
        var wait = api.new Wait(options.timeoutOr(Sandboxes.DEFAULT_WAIT), null);
        int hold = options.wait ? wait.begin() : 0;
        var call = new Heaven.Call(Contract.deleteRequest(id(), Sandboxes.held(hold))).key(options.idempotencyKey);
        call.hold = hold;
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
        var call = new Heaven.Call(Contract.snapshotRequest(id(), name, Fields.of("source_run", source.run()))).key(options.idempotencyKey);
        call.wait = wait;
        while (true) {
            try {
                return Fields.map(api.client.send(call));
            } catch (HeavenException e) {
                if (!e.code().equals("snapshot_uploading")) throw e;
                Integer asked = e.retryAfterSeconds();
                api.client.pause(call, Duration.ofSeconds(asked == null ? 1 : asked));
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
     * Run a shell command as root.
     *
     * <pre>{@code
     * var job = box.exec("mvn -q verify", new SandboxOptions()
     *         .cwd("/work/app").env(Map.of("CI", "1")).onStdout(System.out::print));
     * }</pre>
     *
     * <p>Takes {@code cwd}, {@code env}, {@code stdin}, {@code stdinOpen},
     * {@code stdinTimeoutSeconds}, {@code executionTimeoutSeconds},
     * {@code onStdout} and {@code onStderr}. The command has no time limit
     * unless you set {@code executionTimeoutSeconds}: {@code timeout} only
     * ends the wait, and {@link SandboxJob#cancel()} ends the command. A lost
     * connection does not stop it or run it twice, and the wait goes on for
     * up to 5 minutes. The result has all the output that Heaven keeps, up to
     * 8 MiB. With {@code wait(false)} this returns as soon as the command has
     * started. The idempotency key becomes the ID of the command. When it is
     * not known whether the command started, the exception's
     * {@link HeavenException#outcomeUnknown()} is true and its {@code job()}
     * is that ID. The same call with that key starts it or finds it, and never
     * runs it twice.
     *
     * <p>A command that Heaven ended at its {@code executionTimeoutSeconds} is
     * returned with the state {@code cancelled}, the reason
     * {@code execution_timeout} and its exit code, which can be 0. So check
     * that the state is {@code finished} as well.
     *
     * <p>To send input while the command runs, use {@code stdinOpen(true)}
     * with {@code wait(false)}, and no {@code stdin}. A sandbox that runs
     * since before Heaven had this refuses it with {@code sandbox_outdated},
     * and an older Heaven with {@code invalid_request} and the field
     * {@code stdin_open}. Nothing runs then:
     *
     * <pre>{@code
     * var job = box.exec("sort", new SandboxOptions().stdinOpen(true).wait(false));
     * job.writeStdin("pear\napple\n");
     * job.closeStdin();
     * System.out.print(job.waitFor().stdout());
     * }</pre>
     */
    public SandboxJob exec(String command, SandboxOptions options) {
        var fields = options.fields(Contract.EXEC_FIELDS);
        boolean open = fields.containsKey("stdin_open");
        if (open && options.wait) {
            throw new IllegalArgumentException("stdinOpen needs wait(false). exec then returns the command, and its writeStdin() sends the input.");
        }
        if (open && fields.containsKey("stdin")) {
            throw new IllegalArgumentException("Set either stdin, which is all of the input, or stdinOpen(true). With stdinOpen, send the first part with writeStdin().");
        }
        if (!open && fields.containsKey("stdin_timeout_seconds")) {
            throw new IllegalArgumentException("stdinTimeoutSeconds needs stdinOpen(true).");
        }
        boolean live = options.live();
        var wait = api.new Wait(options.timeout, null);
        int hold = options.wait && !live ? Math.min(FIRST, wait.begin()) : 0;
        fields.putAll(Sandboxes.held(hold));
        var call = new Heaven.Call(Contract.execRequest(id(), Objects.requireNonNull(command, "command"), fields));
        // It becomes the ID of the command.
        if (options.idempotencyKey != null) call.key(Contract.id(options.idempotencyKey));
        call.hold = hold;
        // A key of the caller's can find a command that has more input already.
        var stdin = new Stdin(options.idempotencyKey == null);
        Map<String, Object> answer;
        try {
            answer = Fields.map(api.client.send(call));
            if (Fields.str(answer, "job") == null || Fields.str(answer, "state") == null) throw call.lacks("which command it started");
        } catch (HeavenException e) {
            if (e.outcomeUnknown()) e.about(null, call.key);
            throw e;
        }
        var job = new SandboxJob(new SandboxJob.Home(this), answer, stdin);
        if (!options.wait) return job;
        if (!live) return job.finish(wait);
        return new Follow(job, null, wait).collect(options.onStdout, options.onStderr).checked();
    }

    /**
     * Run a program with exactly these arguments and wait until it ends. See
     * {@link #execArgv(List, SandboxOptions)}.
     */
    public SandboxJob execArgv(List<String> argv) {
        return execArgv(argv, new SandboxOptions());
    }

    /**
     * Run a program with exactly these arguments, as root. Spaces, quotes,
     * {@code $}, {@code *} and empty text have no special meaning, so this is
     * the way to pass on text that you did not write:
     *
     * <pre>{@code
     * box.execArgv(List.of("grep", "-r", "--", pattern, "/work"));
     * }</pre>
     *
     * <p>The first one is the program, found as bash finds a command. This
     * takes the options of {@link #exec(String, SandboxOptions)} and waits in
     * the same way.
     */
    public SandboxJob execArgv(List<String> argv, SandboxOptions options) {
        return exec(quoted(argv), options);
    }

    /** One bash command of literal words. */
    static String quoted(List<String> argv) {
        if (argv.isEmpty()) throw new IllegalArgumentException("Give execArgv a program to run. Nothing was sent.");
        for (String arg : argv) {
            if (arg == null || arg.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("An argument cannot be null or have a NUL character in it. Nothing was sent.");
            }
        }
        return argv.stream().map(arg -> "'" + arg.replace("'", "'\\''") + "'").collect(Collectors.joining(" "));
    }

    /** Read a command by its ID. This never runs it again. */
    public SandboxJob result(String job) {
        return readJob(Contract.resultRequest(id(), job, Map.of()), job, null);
    }

    /**
     * Read only what a command printed after {@code after}, which is the
     * {@link SandboxJob#next()} of an earlier read. Null or "" reads from the
     * start.
     */
    public SandboxJob logs(String job, String after) {
        return readJob(Contract.logsRequest(id(), job, Fields.of("after", "".equals(after) ? null : after)), job, null);
    }

    /** Read a command whose output the caller has up to {@code after}. */
    SandboxJob readJob(Contract.Request request, String job, String after) {
        return new SandboxJob(new SandboxJob.Home(this), api.readJob(request, job), new Stdin(false), after);
    }

    /** List the sandbox's commands, and find one again. */
    public SandboxJobs jobs() {
        return new SandboxJobs(this);
    }

    /** Read, write, copy, list, search and change the sandbox's files and folders. */
    public SandboxFs fs() {
        return new SandboxFs(this);
    }

    /**
     * Copy a file or a whole folder into the sandbox, of any size.
     * {@code remote} is its new path, and a relative one starts in
     * {@code /work}. Links and permissions are kept. Files of the same name
     * are replaced and others stay. Nothing changes until all of it has
     * arrived. Interrupting the thread stops the copy. An error of this
     * computer's is an {@link java.io.UncheckedIOException}.
     *
     * <p>When the last answer is lost, the files may be in place although this
     * throws. {@link HeavenException#outcomeUnknown()} is true then. Look at
     * them in the sandbox, or copy them again.
     */
    public SandboxCopy upload(Path local, String remote) {
        return FolderCopy.upload(api.client, id(), local, remote);
    }

    /**
     * Copy a file or a whole folder out of the sandbox, of any size.
     * {@code local} is its new path. Links and permissions are kept, and
     * nothing is ever written outside {@code local}, whatever the sandbox
     * sends. Files of the same name are replaced and others stay. Nothing
     * changes until all of it has arrived and been checked. Interrupting the
     * thread before then stops the copy.
     */
    public SandboxCopy download(String remote, Path local) {
        return FolderCopy.download(api.client, id(), remote, local);
    }

    /** Read a file of up to 1 MiB. {@link SandboxFs#read} reads larger ones too. */
    public byte[] readFile(String path) {
        return (byte[]) api.client.send(new Heaven.Call(Contract.downloadRequest(id(), path)));
    }

    /** Write a file of up to 1 MiB and return its size in bytes. {@link SandboxFs#write} writes larger ones too. */
    public long writeFile(String path, byte[] bytes) {
        return writeFile(path, bytes, new SandboxOptions());
    }

    /**
     * Write a file of up to 1 MiB and return its size in bytes. Takes only
     * {@code idempotencyKey}. Send a repeat with the same path and bytes.
     */
    public long writeFile(String path, byte[] bytes, SandboxOptions options) {
        options.only();
        // A copy, so that every try sends the same bytes with the key.
        var call = new Heaven.Call(Contract.uploadRequest(id(), path, bytes == null ? null : bytes.clone())).key(options.idempotencyKey);
        Long written = Fields.longOrNull(Fields.map(api.client.send(call)), "bytes");
        if (written == null) throw call.lacks("how much was written");
        return written;
    }

    /**
     * Send one step of a transfer under /work. Pass the {@code run} that the
     * start step returned to every later step. A chunk has up to 512 KiB.
     * Commit with the SHA-256 digest of the whole file. {@code run} and
     * {@code data} can be null.
     *
     * <p>A step takes no idempotency key: its ID, offset and run say what it
     * is. When {@link HeavenException#outcomeUnknown()} is true, send the same
     * step again. If a repeated commit is refused, look at the file: it may be
     * in place already.
     */
    public Map<String, Object> transfer(Map<String, Object> step, String run, byte[] data) {
        if (data != null && data.length > MAX_CHUNK) throw new IllegalArgumentException("A chunk has up to 512 KiB.");
        var call = new Heaven.Call(Contract.transferRequest(id(), step, Fields.of("run", run, "data", data)));
        call.changes = !"download".equals(step.get("direction"));
        call.repeat = "This step may or may not have been done. Send the same step again, with the same id, offset and run. "
                + "If a repeated commit is refused, look at the file.";
        var result = new LinkedHashMap<>(Fields.map(api.client.send(call)));
        if (result.get("data") instanceof String raw) result.put("data", Base64.getDecoder().decode(raw));
        return result;
    }

    /** Read the size and time of the sandbox's save. */
    public Map<String, Object> storage() {
        return api.read(Contract.storageRequest(id()));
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
        return preview(port, visibility, expiresInSeconds, new SandboxOptions());
    }

    /** Get a web address for a port. Takes only {@code idempotencyKey}. */
    public Map<String, Object> preview(int port, String visibility, Integer expiresInSeconds, SandboxOptions options) {
        options.only();
        var fields = Fields.of("visibility", visibility, "expires_in_seconds", expiresInSeconds);
        return withOrigin(api.client.send(Contract.previewRequest(id(), port, fields), options.idempotencyKey));
    }

    /** List the sandbox's web previews. */
    public List<Map<String, Object>> previews() {
        return Fields.rows(api.read(Contract.previewsRequest(id())), "previews").stream().map(Sandbox::withOrigin).toList();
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
        return withdraw(name, revision, new SandboxOptions());
    }

    /** Close a web preview, if {@code revision} is still its current one. Takes only {@code idempotencyKey}. */
    public boolean withdraw(String name, long revision, SandboxOptions options) {
        options.only();
        var call = new Heaven.Call(Contract.withdrawRequest(id(), name, revision)).key(options.idempotencyKey);
        if (!(Fields.map(api.client.send(call)).get("withdrawn") instanceof Boolean closed)) throw call.lacks("whether the preview was closed");
        return closed;
    }

    @Override
    public String toString() {
        return "Sandbox{id=" + id() + ", name=" + name() + ", state=" + state() + "}";
    }
}
