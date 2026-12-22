package dev.heaven.sdk;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Options for one call. Set only what you need.
 *
 * <p>Every call takes {@link #wait(boolean)}, {@link #timeout(Duration)} and
 * {@link #idempotencyKey(String)}. {@code start}, {@code resume} and
 * {@code fork} also take {@link #stopAfterSeconds(long)}, {@code start} takes
 * {@link #discardMemory(boolean)}, {@code fork} takes {@link #name(String)},
 * {@code update} takes {@code stopAfterSeconds} and
 * {@link #idleTimeoutSeconds(long)}, and {@code create} takes everything else.
 */
public final class SandboxOptions {
    private final Map<String, Object> fields = new LinkedHashMap<>();
    boolean wait = true;
    Duration timeout;
    String idempotencyKey;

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

    /** Pauses it after this long without use. 0 is never. */
    public SandboxOptions idleTimeoutSeconds(long seconds) { return set("idle_timeout_seconds", seconds); }

    /** Names and values to find it by. */
    public SandboxOptions labels(Map<String, String> labels) { return set("labels", Map.copyOf(labels)); }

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

    Map<String, Object> all() {
        return new LinkedHashMap<>(fields);
    }

    /** What was set. An option that this call has no use for is refused rather than ignored. */
    Map<String, Object> only(String... allowed) {
        for (String name : fields.keySet()) {
            if (!List.of(allowed).contains(name)) throw new IllegalArgumentException("This call does not take " + name + ".");
        }
        return all();
    }

    Duration timeoutOr(Duration otherwise) {
        return timeout == null ? otherwise : timeout;
    }
}
