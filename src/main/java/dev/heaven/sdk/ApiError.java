package dev.heaven.sdk;

import java.util.Map;

/**
 * One of Heaven's refusals as the lobby sent it: the {@code error} object of
 * {@code {"version":1,"error":{...}}}, or one target's error in a change that
 * names several Computers.
 *
 * <p>Branch on {@link #kind()}; show {@link #message()}, whose wording can
 * change. The kinds are Heaven's ({@code docs/COMMANDS.md}, "JSON contract
 * and durable requests"); constants for them are on {@link HeavenException}.
 *
 * @param kind the category: {@code not_found}, {@code conflict}, ...
 * @param message the explanation for a person
 * @param requestId the change's request ID, or null. Sending the same change
 *     again with it answers the first attempt's outcome.
 * @param operationId the operation to read before repeating the work, or null
 * @param url the page that fixes it (Stripe's or Billing, for
 *     {@code payment_required}), or null
 * @param action the command the message suggests, or null
 * @param retryAfter seconds to wait before sending it again ({@code busy},
 *     {@code rate_limited}, and {@code over_capacity} for a server with no
 *     room, which the SDK never sends again itself), or null
 * @param raw the error object as sent, fields this SDK does not name included
 */
public record ApiError(
        String kind,
        String message,
        String requestId,
        String operationId,
        String url,
        ErrorAction action,
        Integer retryAfter,
        Map<String, Object> raw) {

    /**
     * The command a refusal's message tells the caller to run.
     *
     * @param command the catalog's name, such as {@code pool start}; give it
     *     to {@link Heaven#command}
     * @param line the command as the message quotes it, such as
     *     {@code pool start web}
     */
    public record ErrorAction(String command, String line) {}

    static ApiError fromJson(Map<String, Object> m) {
        Map<String, Object> action = Fields.map(m, "action");
        String kind = Fields.str(m, "kind");
        if (kind == null || kind.isEmpty()) kind = HeavenException.UNKNOWN;
        String message = Fields.str(m, "message");
        return new ApiError(
                kind,
                message == null || message.isEmpty() ? kind : message,
                Fields.str(m, "request_id"),
                Fields.str(m, "operation_id"),
                Fields.str(m, "url"),
                action.isEmpty() ? null : new ErrorAction(Fields.text(action, "command"), Fields.text(action, "line")),
                Fields.integerOrNull(m, "retry_after"),
                Fields.frozen(m));
    }

    static ApiError of(String kind, String message, String requestId, Integer retryAfter) {
        return new ApiError(kind, message, requestId, null, null, null, retryAfter, Map.of());
    }

    ApiError withRequestId(String id) {
        return new ApiError(kind, message, id, operationId, url, action, retryAfter, raw);
    }

    ApiError withRetryAfter(Integer seconds) {
        return new ApiError(kind, message, requestId, operationId, url, action, seconds, raw);
    }
}
