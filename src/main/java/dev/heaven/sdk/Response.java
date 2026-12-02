package dev.heaven.sdk;

import java.util.List;
import java.util.Map;

/**
 * One answer from {@link Heaven#request} or {@link Heaven#command}.
 *
 * @param data the decoded {@code data}: a {@code Map}, {@code List},
 *     {@code String}, {@code Long}, {@code Double}, {@code Boolean} or null
 * @param status the HTTP status
 * @param headers the answer's headers, by lower-case name
 * @param heavenRequestId {@code Heaven-Request-Id}, to quote to support, or null
 * @param exitStatus {@code Heaven-Exit-Status}, the status the command ends
 *     with over SSH (1 when some targets of a change failed), or null
 */
public record Response(Object data, int status, Map<String, List<String>> headers, String heavenRequestId, Integer exitStatus) {

    /** {@link #data()} as an object, or an empty map when it is not one. */
    public Map<String, Object> dataMap() {
        return Fields.map(data);
    }

    @Override
    public String toString() {
        return "Response{status=" + status + ", heavenRequestId=" + heavenRequestId + ", data=" + data + "}";
    }
}
