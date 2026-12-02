package dev.heaven.sdk;

import java.util.Map;

/**
 * An accepted change to one Computer.
 *
 * @param id the operation's ID, for {@link Operations#get} and {@link Operations#waitFor}
 * @param kind the change: {@code create}, {@code delete}, {@code restart}, ...
 * @param computerId the Computer's stable ID
 * @param state {@code accepted}, {@code complete}, {@code failed} or {@code superseded}
 * @param revision the Computer's revision the change made
 * @param message an explanation of a failure and any next step, or null
 * @param errorCode the recorded failure code, or null
 * @param createdAt when Heaven accepted it (RFC 3339), or null
 * @param completedAt when it reached its final state, or null while unfinished
 * @param raw the decoded operation as sent
 */
public record ComputerOperation(
        String id,
        String kind,
        String computerId,
        String state,
        long revision,
        String message,
        String errorCode,
        String createdAt,
        String completedAt,
        Map<String, Object> raw)
        implements Operation {

    static ComputerOperation fromJson(Map<String, Object> m) {
        return new ComputerOperation(
                Fields.text(m, "id"),
                Fields.text(m, "kind"),
                Fields.text(m, "computer_id"),
                Fields.text(m, "state"),
                Fields.number(m, "revision", 0),
                Fields.str(m, "message"),
                Fields.str(m, "error_code"),
                Fields.str(m, "created_at"),
                Fields.str(m, "completed_at"),
                Fields.frozen(m));
    }

    @Override
    public String toString() {
        return "ComputerOperation{id=" + id + ", kind=" + kind + ", computerId=" + computerId + ", state=" + state + "}";
    }
}
