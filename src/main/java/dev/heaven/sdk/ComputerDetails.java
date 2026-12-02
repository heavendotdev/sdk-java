package dev.heaven.sdk;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * One Computer read by name or ID ({@code GET /v1/computer/?computer=NAME}),
 * with its latest operations.
 *
 * @param id its stable ID
 * @param name its name
 * @param state {@code running}, {@code stopped}, ...
 * @param pool its pool's name, or null
 * @param stateMessage why it is in that state, or null
 * @param sshDest {@code NAME@DOMAIN} for ssh, or null
 * @param url its website, or null
 * @param operations its latest operations you may read
 * @param withheld the parts of the answer your credential may not read
 * @param raw the decoded {@code data} as sent: access, ports, snapshots and the rest
 */
public record ComputerDetails(
        String id,
        String name,
        String state,
        String pool,
        String stateMessage,
        String sshDest,
        String url,
        List<ComputerOperation> operations,
        List<String> withheld,
        Map<String, Object> raw) {

    static ComputerDetails fromJson(Map<String, Object> m) {
        Map<String, Object> view = Fields.map(m, "computer");
        Map<String, Object> saved = Fields.map(view, "computer");
        List<ComputerOperation> ops = new ArrayList<>();
        for (Object o : Fields.list(m, "operations")) ops.add(ComputerOperation.fromJson(Fields.map(o)));
        return new ComputerDetails(
                Fields.text(saved, "id"),
                Fields.text(saved, "name"),
                Fields.text(view, "state"),
                Fields.str(view, "pool_name"),
                Fields.str(view, "state_message"),
                Fields.str(view, "ssh_dest"),
                Fields.str(view, "url"),
                List.copyOf(ops),
                Fields.strings(m, "withheld"),
                Fields.frozen(m));
    }

    @Override
    public String toString() {
        return "ComputerDetails{name=" + name + ", id=" + id + ", state=" + state + "}";
    }
}
