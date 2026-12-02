package dev.heaven.sdk;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A delete's answer: one {@link Deleted} per Computer, in order.
 *
 * <p>A Computer refused as {@code unavailable} was not tried; sending the
 * same delete again with {@link #requestId()} deletes it and answers the
 * others as they were.
 *
 * @param results each Computer's part
 * @param requestId the request ID the delete was accepted under
 * @param recovery what can still be recovered, or null
 * @param raw the decoded {@code data} as sent
 */
public record DeleteResult(List<Deleted> results, String requestId, String recovery, Map<String, Object> raw) {

    /**
     * One Computer's part of a delete: its operation, or the refusal that
     * left it as it was.
     *
     * @param computerId the Computer's ID
     * @param computerName the Computer's name
     * @param operation the accepted delete, or null when refused
     * @param error the refusal, or null when accepted. It is a value, not thrown.
     * @param raw the decoded result as sent ({@code backup} and the rest)
     */
    public record Deleted(String computerId, String computerName, ComputerOperation operation, ApiError error, Map<String, Object> raw) {
        static Deleted fromJson(Map<String, Object> m) {
            Map<String, Object> target = Fields.map(m, "computer");
            Map<String, Object> op = Fields.map(m, "operation");
            Map<String, Object> err = Fields.map(m, "error");
            return new Deleted(
                    Fields.text(target, "id"),
                    Fields.text(target, "name"),
                    op.isEmpty() ? null : ComputerOperation.fromJson(op),
                    err.isEmpty() ? null : ApiError.fromJson(err),
                    Fields.frozen(m));
        }

        @Override
        public String toString() {
            return "Deleted{computerName=" + computerName + ", operation=" + operation + ", error=" + error + "}";
        }
    }

    /** The Computers refused, each with its {@code error}. */
    public List<Deleted> failed() {
        return results.stream().filter(r -> r.error() != null).toList();
    }

    static DeleteResult fromJson(Map<String, Object> m) {
        List<Deleted> rs = new ArrayList<>();
        for (Object o : Fields.list(m, "results")) rs.add(Deleted.fromJson(Fields.map(o)));
        return new DeleteResult(List.copyOf(rs), Fields.text(m, "request_id"), Fields.str(m, "recovery"), Fields.frozen(m));
    }

    @Override
    public String toString() {
        return "DeleteResult{results=" + results + ", requestId=" + requestId + "}";
    }
}
