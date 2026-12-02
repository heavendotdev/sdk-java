package dev.heaven.sdk;

import java.util.List;
import java.util.Map;

/**
 * One Computer as a list ({@code GET /v1/computer/}) shows it.
 *
 * @param id its stable ID
 * @param name its name, unique across Heaven
 * @param pool its pool's name
 * @param poolId its pool's ID, or null
 * @param state {@code running}, {@code stopped}, {@code failed}, ...
 * @param stateMessage why it is in that state, or null
 * @param access your access: {@code owner}, {@code root}, ...
 * @param sshDest {@code NAME@DOMAIN} for ssh, or null
 * @param url its website, or null
 * @param tags its tags
 * @param createdAt when it was created (RFC 3339), or null
 * @param raw the decoded entry as sent (size, image, sharing, health, ...)
 */
public record Computer(
        String id,
        String name,
        String pool,
        String poolId,
        String state,
        String stateMessage,
        String access,
        String sshDest,
        String url,
        List<String> tags,
        String createdAt,
        Map<String, Object> raw) {

    static Computer fromJson(Map<String, Object> m) {
        return new Computer(
                Fields.text(m, "id"),
                Fields.text(m, "name"),
                Fields.text(m, "pool"),
                Fields.str(m, "pool_id"),
                Fields.text(m, "state"),
                Fields.str(m, "state_message"),
                Fields.text(m, "access"),
                Fields.str(m, "ssh_dest"),
                Fields.str(m, "url"),
                Fields.strings(m, "tags"),
                Fields.str(m, "created_at"),
                Fields.frozen(m));
    }

    @Override
    public String toString() {
        return "Computer{name=" + name + ", id=" + id + ", pool=" + pool + ", state=" + state + "}";
    }
}
