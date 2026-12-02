package dev.heaven.sdk;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Operations: {@code heaven.operations()}. */
public final class Operations {
    /** The longest wait one {@code operation view} request takes. */
    public static final Duration MAX_WAIT_PER_REQUEST = Duration.ofMinutes(10);

    private final Heaven heaven;

    Operations(Heaven heaven) {
        this.heaven = heaven;
    }

    /** An operation or operation group as it is now ({@code GET /v1/operation/}). */
    public Operation get(String operationId) {
        Objects.requireNonNull(operationId, "operationId");
        Response r = heaven.call(Heaven.Call.read("/v1/operation/", Map.of("operation", operationId)));
        return Operation.fromView(r.dataMap());
    }

    /**
     * Waits until the operation finishes or {@code timeout} passes, and
     * answers it as it is then. One still {@code accepted} at the deadline is
     * answered, not thrown: the work goes on, and waiting again picks it up.
     *
     * <p>Each request asks the lobby to wait (at most 10 minutes; a longer
     * timeout is several requests). When a wait ends with the operation
     * unfinished, the lobby answers 503 {@code unknown} naming this
     * operation (a group's may name none); the SDK then reads it once by ID,
     * without waiting, and answers that read (a timeout over 10 minutes
     * waits again until its deadline). Heaven's own {@code busy},
     * {@code rate_limited} or {@code unavailable} is waited out and the wait
     * sent again. Anything else is thrown: another refusal, an
     * {@code unknown} naming another operation, and an answer lost, cut
     * short or not Heaven's, so no state is ever guessed. Waiting only
     * reads; it never sends a change.
     */
    public Operation waitFor(String operationId, Duration timeout) {
        Objects.requireNonNull(operationId, "operationId");
        long deadline = System.nanoTime() + Math.max(0, timeout.toNanos());
        while (true) {
            long left = deadline - System.nanoTime();
            if (left <= 0) return get(operationId);
            long secs = Math.min(Math.max(1, (left + 999_999_999L) / 1_000_000_000L), MAX_WAIT_PER_REQUEST.toSeconds());
            boolean lastWait = left <= MAX_WAIT_PER_REQUEST.toNanos();
            Map<String, Object> q = new LinkedHashMap<>();
            q.put("operation", operationId);
            q.put("wait", true);
            q.put("timeout", secs + "s");
            Heaven.Call call = Heaven.Call.read("/v1/operation/", q)
                    .timeout(Duration.ofSeconds(secs).plus(Duration.ofSeconds(30)))
                    .retries(0);
            try {
                Operation op = Operation.fromView(heaven.call(call).dataMap());
                if (op.done()) return op;
            } catch (HeavenException e) {
                if (waitEnded(e, operationId)) {
                    // The lobby's word that this operation is unfinished:
                    // read it once, as it is now.
                    Operation op = get(operationId);
                    // This wait asked for the time left, so its end is the
                    // deadline: answer the read. A wait cut to 10 minutes
                    // of a longer timeout goes on.
                    if (op.done() || lastWait || System.nanoTime() - deadline >= 0) return op;
                    continue;
                }
                boolean passes = e.fromHeaven()
                        && (e.is(HeavenException.BUSY) || e.is(HeavenException.RATE_LIMITED) || e.is(HeavenException.UNAVAILABLE));
                if (!passes) throw e;
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return get(operationId);
                long pause = e.retryAfter() != null ? e.retryAfter() * 1_000_000_000L : 1_000_000_000L;
                heaven.pause(Duration.ofNanos(Math.min(pause, remaining)));
            }
        }
    }

    /**
     * Heaven's own 503 {@code unknown} about this operation: its wait ended
     * before it did. A single operation's names it in {@code operation_id};
     * a group's may name none. One naming another operation is not this.
     */
    static boolean waitEnded(HeavenException e, String operationId) {
        String named = e.operationId();
        return e.fromHeaven() && e.status() == 503 && e.is(HeavenException.UNKNOWN)
                && (named == null || named.isEmpty() || operationId.equals(named));
    }

    /** {@link #waitFor(String, Duration)} for an operation already read. */
    public Operation waitFor(Operation operation, Duration timeout) {
        return waitFor(operation.id(), timeout);
    }
}
