package dev.heaven.sdk;

import java.util.Map;

/**
 * Why something is in a state that you did not ask for.
 *
 * @param code what to branch on, such as {@code idle}
 * @param message what to show
 */
public record SandboxReason(String code, String message) {
    static SandboxReason from(Map<String, Object> status) {
        var reason = Fields.map(status, "reason");
        return reason.isEmpty() ? null : new SandboxReason(Fields.text(reason, "code"), Fields.text(reason, "message"));
    }
}
