package dev.heaven.sdk;

import java.util.Map;

/**
 * A change Heaven accepted for one Computer: its operation, and the request
 * ID that names the change across retries.
 *
 * @param operation the accepted operation; its {@code computerId} is the
 *     Computer's stable ID
 * @param requestId the request ID the change was accepted under
 * @param name the Computer's name, for a create, or null
 * @param sshDest {@code NAME@DOMAIN} for ssh, for a create, or null
 * @param url the Computer's website, for a create, or null
 * @param raw the decoded {@code data} as sent ({@code notes} and the rest)
 */
public record Accepted(
        ComputerOperation operation, String requestId, String name, String sshDest, String url, Map<String, Object> raw) {

    static Accepted fromJson(Map<String, Object> m) {
        return new Accepted(
                ComputerOperation.fromJson(Fields.map(m, "operation")),
                Fields.text(m, "request_id"),
                Fields.str(m, "name"),
                Fields.str(m, "ssh_dest"),
                Fields.str(m, "url"),
                Fields.frozen(m));
    }

    @Override
    public String toString() {
        return "Accepted{name=" + name + ", requestId=" + requestId + ", operation=" + operation + "}";
    }
}
