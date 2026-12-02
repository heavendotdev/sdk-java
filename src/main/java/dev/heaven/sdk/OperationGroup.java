package dev.heaven.sdk;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A change spanning several Computers or account steps (a pool snapshot, a
 * split, an account deletion). Its state is its members': accepted while any
 * is, failed if any failed or was superseded, otherwise complete.
 *
 * @param id the group's ID
 * @param kind the change
 * @param state {@code accepted}, {@code complete}, {@code failed} or {@code superseded}
 * @param operations the Computer operations it accepted, each as it is now
 * @param message an explanation, or null
 * @param createdAt when Heaven accepted it, or null
 * @param completedAt when it finished, or null
 * @param raw the decoded group as sent, its steps included
 */
public record OperationGroup(
        String id,
        String kind,
        String state,
        List<ComputerOperation> operations,
        String message,
        String createdAt,
        String completedAt,
        Map<String, Object> raw)
        implements Operation {

    static OperationGroup fromJson(Map<String, Object> m) {
        List<ComputerOperation> ops = new ArrayList<>();
        for (Object o : Fields.list(m, "operations")) ops.add(ComputerOperation.fromJson(Fields.map(o)));
        return new OperationGroup(
                Fields.text(m, "id"),
                Fields.text(m, "kind"),
                Fields.text(m, "state"),
                List.copyOf(ops),
                Fields.str(m, "message"),
                Fields.str(m, "created_at"),
                Fields.str(m, "completed_at"),
                Fields.frozen(m));
    }

    @Override
    public String toString() {
        return "OperationGroup{id=" + id + ", kind=" + kind + ", state=" + state + ", operations=" + operations.size() + "}";
    }
}
