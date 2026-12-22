package dev.heaven.sdk;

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
 * </ul>
 */
public class HeavenException extends RuntimeException {
    private static final long serialVersionUID = 2L;

    private final String code;
    private final Integer status;
    private final transient Map<String, Object> details;
    private final String idempotencyKey;
    private String run;
    private String job;

    HeavenException(String code, String message, Integer status, Map<String, Object> details, String idempotencyKey) {
        super(message);
        this.code = code;
        this.status = status;
        this.details = details;
        this.idempotencyKey = idempotencyKey;
        this.run = Fields.str(details, "run");
        this.job = Fields.str(details, "job");
    }

    /** Name what a read was about. */
    void about(String run, String job) {
        if (run != null) this.run = run;
        if (job != null) this.job = job;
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

    /** The run to look at, or null. */
    public String run() { return run; }

    /** The ID of the command to look at, or null. */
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
     * with it again and it is never done twice.
     */
    public String idempotencyKey() { return idempotencyKey; }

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
