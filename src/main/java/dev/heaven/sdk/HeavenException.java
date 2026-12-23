package dev.heaven.sdk;

import java.util.Collections;
import java.util.Map;

/**
 * A request that Heaven refused, or one that got no usable answer.
 *
 * <p>Branch on {@link #code()}. Show {@link #getMessage()}, whose wording can
 * change. Heaven can add codes, so keep a default branch. These codes come
 * from the SDK itself:
 *
 * <ul>
 * <li>{@code no_answer}: no usable answer arrived.
 * <li>{@code interrupted}: your thread was interrupted. Its interrupt flag is
 *     still set.
 * <li>{@code sandbox_failed} and {@code job_failed}: a wait ended without the
 *     result it was for.
 * <li>{@code timeout}: the wait took too long.
 * <li>{@code cleanup_failed}: a new sandbox did not start and could not be
 *     deleted.
 * <li>{@code stdin_offset}: a command has more or less input than you wrote
 *     through this job. Say with {@link SandboxJob#writeStdinAt} where yours
 *     goes on. Nothing was sent.
 * <li>{@code stdin_conflict}: a write failed and some of it may have arrived,
 *     so write the same data again before anything else. Or something else
 *     wrote to the command's input.
 * <li>{@code stdin_closed}: a command takes no more input, and may not have
 *     all that you wrote.
 * </ul>
 */
public class HeavenException extends RuntimeException {
    private static final long serialVersionUID = 2L;

    private final String code;
    private final Integer status;
    private final transient Map<String, Object> details;
    private String idempotencyKey;
    private boolean outcomeUnknown;
    private String run;
    private String job;
    private transient Sandbox sandbox;

    HeavenException(String code, String message, Integer status, Map<String, Object> details, String idempotencyKey) {
        super(message);
        this.code = code;
        this.status = status;
        this.details = details;
        this.idempotencyKey = idempotencyKey;
        this.run = Fields.str(details, "run");
        this.job = Fields.str(details, "job");
    }

    /** An answer that lacks what was asked for never passes for a "no" or for nothing. */
    static HeavenException unusable(String what) {
        return new HeavenException("no_answer", "Heaven's answer does not say " + what + ". Try again in a moment.", null, Map.of(), null);
    }

    /** Name what a read was about. */
    void about(String run, String job) {
        if (run != null) this.run = run;
        if (job != null) this.job = job;
    }

    /** Name the change that this error is about, and whether an earlier try may have made it. */
    void sent(String key, boolean unknown) {
        if (idempotencyKey == null) idempotencyKey = key;
        outcomeUnknown |= unknown;
    }

    /** The same error with more to say about the sandbox that it leaves behind. */
    HeavenException leaving(Sandbox sandbox, String more) {
        var e = new HeavenException(code, getMessage() + " " + more, status, details, idempotencyKey);
        e.about(sandbox.run(), job);
        e.outcomeUnknown = outcomeUnknown;
        e.sandbox = sandbox;
        e.initCause(this);
        return e;
    }

    /** Why it failed, such as {@code insufficient_credit}. */
    public String code() { return code; }

    /** The HTTP status, or null when no answer arrived. */
    public Integer status() { return status; }

    /** The option or field that is wrong, or null. */
    public String field() { return text("field"); }

    /** The permission that the key lacks, or null. */
    public String permission() { return text("permission"); }

    /** The state that ruled the request out, or null. */
    public String state() { return text("state"); }

    /**
     * The sandbox that is still there although the call failed, or null. A
     * wait that failed or took too long has it, and so has
     * {@link Sandboxes#getOrCreate}, which never deletes a sandbox. It is
     * null for a command from {@link Sandboxes#attach}, whose sandbox was not
     * read.
     */
    public Sandbox sandbox() { return sandbox; }

    /** The run to look at, or null. */
    public String run() { return run; }

    /**
     * The ID of the command to look at, or null. When it is not known whether
     * an {@code exec} started its command, this is the ID that it has if it
     * did.
     */
    public String job() { return job; }

    /** The limit that was hit, or null. */
    public Long limit() { return number("limit"); }

    /** How much credit is missing, in millionths of a US dollar, or null. */
    public Long missingMicros() { return number("missing_micros"); }

    /**
     * Seconds, or null. When set, nothing is wrong with the request. The SDK
     * sent it again after this wait, and it was still refused.
     */
    public Integer retryAfterSeconds() {
        return details == null ? null : Fields.integerOrNull(details, "retry_after_seconds");
    }

    /**
     * The key that the change was sent with, or null. Send the same change
     * with it again and it is never done twice. A read has none. Nor has
     * input to a command, a copy or a step of {@link Sandbox#transfer}, which
     * need none to be repeated.
     */
    public String idempotencyKey() { return idempotencyKey; }

    /**
     * Whether the change may have been made although this was thrown. So it
     * is when any try of the request got no usable answer or a 503, also when
     * the last one was refused: {@link #code()} and {@link #status()} are
     * those of the last. It is also true when Heaven says with a refusal that
     * an earlier request with this key went out. A read, any other refusal
     * and a request that never reached Heaven are false.
     *
     * <p>What to do next depends on the change:
     *
     * <ul>
     * <li>With the code {@code outcome_unknown}, the sandbox did not confirm
     *     a change of {@link Sandbox#fs()}, and Heaven will not learn more.
     *     The same key only gets this answer again, and a new one can make the
     *     change twice. Look at the path first.
     * <li>With an {@link #idempotencyKey()}, make the identical call again
     *     with that key in its {@link SandboxOptions}. That makes the change
     *     if it was not made, and otherwise answers what became of it. A new
     *     key can make it twice.
     * <li>After {@code writeStdin}, {@code writeStdinAt} or
     *     {@code closeStdin}, some of the input may have arrived. Make the
     *     same call with the same data again. The command gets nothing twice.
     * <li>After {@link Sandbox#transfer}, send the same step again, with the
     *     same ID, offset and run.
     * <li>After {@link Sandbox#upload}, {@link SandboxFs#copyFromLocal} or a
     *     {@link SandboxFs#write} of more than 1 MiB, the files may be in
     *     place. Look at them in the sandbox, or copy them again.
     * </ul>
     */
    public boolean outcomeUnknown() { return outcomeUnknown; }

    /** All that Heaven said about the error, with any field that this SDK does not know. Empty for the SDK's own codes. */
    public Map<String, Object> details() {
        return details == null ? Map.of() : Collections.unmodifiableMap(details);
    }

    private String text(String name) {
        return details == null ? null : Fields.str(details, name);
    }

    private Long number(String name) {
        return details == null ? null : Fields.longOrNull(details, name);
    }

    @Override
    public String toString() {
        return getClass().getName() + ": " + getMessage() + " (" + code + ")";
    }
}
