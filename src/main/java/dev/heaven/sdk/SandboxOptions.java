package dev.heaven.sdk;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Options for one call. Set only what you need.
 *
 * <p>Every call takes {@link #wait(boolean)}, {@link #timeout(Duration)} and
 * {@link #idempotencyKey(String)}. {@code start}, {@code resume} and
 * {@code fork} also take {@link #stopAfterSeconds(long)},
 * {@link #idleTimeoutSeconds(long)} and {@link #queueTimeoutSeconds(long)},
 * {@code start} takes {@link #discardMemory(boolean)}, {@code fork} takes
 * {@link #name(String)}, {@link #labels(Map)} and {@link #copyLabels(boolean)}, {@code update} takes
 * {@code stopAfterSeconds}, {@code idleTimeoutSeconds} and {@code labels}, {@code exec} and
 * {@code execArgv} take {@link #cwd(String)}, {@link #env(Map)},
 * {@link #stdin(String)}, {@link #stdinOpen(boolean)},
 * {@link #stdinTimeoutSeconds(long)}, {@link #executionTimeoutSeconds(long)},
 * {@link #onStdout(Consumer)} and {@link #onStderr(Consumer)}, a command's {@code cancel} takes
 * {@link #force(boolean)}, the file system's {@code mkdir} takes
 * {@link #parents(boolean)} and its {@code edit} {@link #expectedSha256(String)},
 * and {@code create} takes the options of a sandbox. {@code writeFile}, the
 * file system's {@code write}, {@code preview}, {@code withdraw}, {@code deleteSnapshot} and the
 * {@code cancel} of a queued start take only the key. A call refuses an option
 * that it has no use for.
 */
public final class SandboxOptions {
    private final Map<String, Object> fields = new LinkedHashMap<>();
    boolean wait = true;
    Duration timeout;
    String idempotencyKey;
    Consumer<String> onStdout;
    Consumer<String> onStderr;

    /** Options with nothing set. */
    public SandboxOptions() {}

    /** A name that no other sandbox of the project has. */
    public SandboxOptions name(String name) { return set("name", name); }

    /** small, medium or large. */
    public SandboxOptions size(String size) { return set("size", size); }

    /** Lets it run virtual machines. Its memory cannot be saved. */
    public SandboxOptions nested(boolean nested) { return set("nested", nested); }

    /** Sets an end time. The files are kept. */
    public SandboxOptions stopAfterSeconds(long seconds) { return set("stop_after_seconds", seconds); }

    /**
     * Starts a paused sandbox from its files. Its saved programs are lost.
     * Without this, such a start is refused with {@code memory_saved}.
     */
    public SandboxOptions discardMemory(boolean discard) { return set("discard_memory", discard); }

    /**
     * Pauses it after this long without use. 0 is never. A running command,
     * typing and an open connection are use. It stays with the sandbox. A
     * fork keeps its original's unless you set this.
     */
    public SandboxOptions idleTimeoutSeconds(long seconds) { return set("idle_timeout_seconds", seconds); }

    /**
     * How long Heaven keeps this start in its queue while it has no room, from
     * 1 second to 86400 (a day). Without it, the start waits as long as it
     * always has. A start that is still queued at the end never runs and
     * costs nothing: a new sandbox ends as {@code failed} and a saved one
     * stays as it was, with the reason {@code queue_expired}. This limits
     * only Heaven's queue. {@link #timeout(Duration)} ends your wait, and when
     * it ends first, a new sandbox is deleted.
     */
    public SandboxOptions queueTimeoutSeconds(long seconds) { return set("queue_timeout_seconds", seconds); }

    /**
     * Names and values to find it by. For a fork, these are all of its
     * labels, and an empty map gives it none. Without this, a fork has no
     * labels, as before. With {@link #copyLabels(boolean)}, they change the
     * original's instead: a value sets that label and {@code ""} leaves it
     * out. Its original's labels never change. For an update, they change the
     * sandbox's in the same way.
     */
    public SandboxOptions labels(Map<String, String> labels) { return set("labels", Map.copyOf(labels)); }

    /**
     * For a fork: start from the labels that its original has when Heaven
     * accepts the fork, changed by {@link #labels(Map)}. A repeat with the
     * same idempotency key gets the same fork with the same labels, even
     * after someone changed the original's. It needs the {@code status}
     * permission. False, the default, sends nothing.
     */
    public SandboxOptions copyLabels(boolean copy) { return set("copy_labels", copy ? Boolean.TRUE : null); }

    /** The most that all its runs may cost together, in millionths of a US dollar. */
    public SandboxOptions budgetMicros(long micros) { return set("budget_micros", micros); }

    /** off, integrations or the only hosts it may reach, such as {@code domains:github.com,*.example.org}. */
    public SandboxOptions outbound(String outbound) { return set("outbound", outbound); }

    /** The snapshot to start from. It keeps its own size, mode and limits. */
    public SandboxOptions snapshot(String snapshot) { return set("snapshot", snapshot); }

    /** A template of the project, with its digest. */
    public SandboxOptions template(String template, String digest) {
        return set("template", template).set("template_digest", digest);
    }

    /** The folder a command runs in. Default {@code /work}. */
    public SandboxOptions cwd(String folder) { return set("cwd", folder); }

    /** Environment variables of a command, on top of the sandbox's own. */
    public SandboxOptions env(Map<String, String> variables) { return set("env", Map.copyOf(variables)); }

    /**
     * All that a command reads from its standard input, up to 1 MiB. For more,
     * or to answer the command while it runs, use {@link #stdinOpen(boolean)}
     * instead.
     */
    public SandboxOptions stdin(String text) {
        fields.remove("encoding");
        return set("stdin", text);
    }

    /** All that a command reads from its standard input, byte for byte, up to 1 MiB. */
    public SandboxOptions stdin(byte[] bytes) {
        if (bytes == null) {
            fields.remove("encoding");
            return set("stdin", null);
        }
        return set("stdin", Contract.encoded(bytes)).set("encoding", "base64");
    }

    /**
     * Keeps a command's input open, for {@link SandboxJob#writeStdin(byte[])}
     * and {@link SandboxJob#closeStdin()}. Send the first part with
     * {@code writeStdin} too: {@code exec} refuses this together with
     * {@link #stdin(String) stdin}. It needs {@code wait(false)}, because the
     * command waits for you.
     */
    public SandboxOptions stdinOpen(boolean open) { return set("stdin_open", open ? Boolean.TRUE : null); }

    /**
     * With {@link #stdinOpen(boolean)}: Heaven cancels the command when its
     * input is still open and nothing was sent for this long, from 1 second
     * to 86400 (a day). Input that your program stopped sending halfway then
     * never looks complete. The command's {@code state()} is then
     * {@code cancelled}, whatever its exit code. Writing no bytes says that you are still there.
     * Without it, the input stays open until you close it or the command ends.
     */
    public SandboxOptions stdinTimeoutSeconds(long seconds) { return set("stdin_timeout_seconds", seconds); }

    /**
     * Has Heaven cancel the command when it still runs this long after it
     * started, from 1 second to 86400 (a day). This limits the command itself,
     * also while nobody waits for it. {@link #timeout(Duration)} ends only
     * your wait, and {@link #stdinTimeoutSeconds(long)} is about input. The
     * command's {@code state()} is then {@code cancelled} with the reason
     * {@code execution_timeout}, whatever its exit code: one that ends well on
     * the signal has 0. Without this, a command has no time limit.
     */
    public SandboxOptions executionTimeoutSeconds(long seconds) {
        // 0 is no limit in other options, and a command must not run on without the one that was asked for.
        if (seconds < 1) throw new IllegalArgumentException("executionTimeoutSeconds is from 1 to 86400. Leave it out for no limit.");
        return set("execution_timeout_seconds", seconds);
    }

    /**
     * Gets a command's output as it writes it, while {@code exec} waits. The
     * result has all of it as well. Text that a read ends in the middle of
     * comes whole with the next one. When it throws, the wait ends with that
     * exception and the command keeps running.
     */
    public SandboxOptions onStdout(Consumer<String> onStdout) {
        this.onStdout = onStdout;
        return this;
    }

    /** The same for what the command prints as errors. */
    public SandboxOptions onStderr(Consumer<String> onStderr) {
        this.onStderr = onStderr;
        return this;
    }

    /** For a command's {@code cancel}: kill it at once rather than after 10 seconds. */
    public SandboxOptions force(boolean force) { return set("force", force); }

    /** For {@link SandboxFs#mkdir}: make the folders above it too. */
    public SandboxOptions parents(boolean parents) { return set("parents", parents); }

    /**
     * For {@link SandboxFs#edit}: change the file only if it still has this
     * SHA-256 digest, in hexadecimal. Null and "" are refused, because an edit
     * without the check could undo what someone else wrote.
     */
    public SandboxOptions expectedSha256(String digest) {
        if (digest == null || digest.isEmpty()) throw new IllegalArgumentException("Give expectedSha256 the digest of the file. Leave it out to edit without the check.");
        return set("expected_sha256", digest);
    }

    /**
     * Set to false to return as soon as Heaven has accepted the request. A
     * sandbox that you create this way is yours to delete.
     */
    public SandboxOptions wait(boolean wait) {
        this.wait = wait;
        return this;
    }

    /** How long to wait. The default is 5 minutes for a sandbox and no limit for a command. */
    public SandboxOptions timeout(Duration timeout) {
        this.timeout = timeout;
        return this;
    }

    /**
     * Your own key for this change, from {@link Heaven#newIdempotencyKey()}.
     * Save it before you send the change if you may need to send it again.
     *
     * <p>A key belongs to one change. Use it only to send that change again
     * after the call before it has ended, and never in two programs or
     * threads at once. Two creates with one key get the same sandbox, and one
     * that gives up on the start deletes it for the other too.
     */
    public SandboxOptions idempotencyKey(String key) {
        this.idempotencyKey = key;
        return this;
    }

    private SandboxOptions set(String name, Object value) {
        if (value == null) fields.remove(name);
        else fields.put(name, value);
        return this;
    }

    /** What was set for a new sandbox. */
    Map<String, Object> all() {
        return only(Contract.CREATE_FIELDS);
    }

    /** What was set. An option that this call has no use for is refused rather than ignored. */
    Map<String, Object> only(String... allowed) {
        return withoutOutput(fields(allowed));
    }

    /** What was set, of {@code allowed}. */
    Map<String, Object> fields(String... allowed) {
        for (String name : fields.keySet()) {
            if (!List.of(allowed).contains(name)) throw new IllegalArgumentException("This call does not take " + name + ".");
        }
        return new LinkedHashMap<>(fields);
    }

    private Map<String, Object> withoutOutput(Map<String, Object> fields) {
        if (onStdout != null || onStderr != null) throw new IllegalArgumentException("This call does not take onStdout or onStderr.");
        return fields;
    }

    /** Whether a command's output goes to a callback, which needs the wait. */
    boolean live() {
        boolean live = onStdout != null || onStderr != null;
        if (live && !wait) {
            throw new IllegalArgumentException("onStdout and onStderr need the wait. With wait(false), read the output with stream().");
        }
        return live;
    }

    Duration timeoutOr(Duration otherwise) {
        return timeout == null ? otherwise : timeout;
    }
}
