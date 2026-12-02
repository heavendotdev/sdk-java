package dev.heaven.sdk;

import java.util.Map;
import java.util.Set;

/**
 * What a change is doing, as {@code GET /v1/operation/} answers it: one
 * Computer's {@link ComputerOperation}, or an {@link OperationGroup} that
 * spans several (a pool snapshot, a split, an account deletion).
 *
 * <p>{@link #state()} is {@code accepted} (saved, unfinished),
 * {@code complete}, {@code failed} or {@code superseded}. Accepted work goes
 * on after the client disconnects.
 */
public sealed interface Operation permits ComputerOperation, OperationGroup {
    /** The states after which nothing more happens to an operation. */
    Set<String> FINISHED = Set.of("complete", "failed", "superseded");

    String id();

    String kind();

    String state();

    /** An explanation of a failure and any next step, or null. */
    String message();

    /** The decoded operation as sent, fields this SDK does not name included. */
    Map<String, Object> raw();

    /** Whether it reached a final state. */
    default boolean done() {
        return FINISHED.contains(state());
    }

    /** Whether it finished and succeeded. */
    default boolean ok() {
        return "complete".equals(state());
    }

    /** The operation or group in an {@code operation view} answer's {@code data}. */
    static Operation fromView(Map<String, Object> data) {
        Map<String, Object> op = Fields.map(data, "operation");
        if (op.containsKey("computer_id")) return ComputerOperation.fromJson(op);
        return OperationGroup.fromJson(op);
    }
}
