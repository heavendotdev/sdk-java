package dev.heaven.sdk;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * A lobby that keeps what it is told, answering in the shapes of the lobby's
 * own recorded answers (fixtures/lobby_responses.json): creates make
 * Computers (the same request ID answers the same create), operations finish
 * when read, exec runs a few known commands, and deletes remove Computers by
 * name or ID. For the example and the external consumer check.
 */
final class Lobby implements Function<FakeHeaven.Seen, FakeHeaven.Reply> {
    static final Map<String, Object> RESPONSES = Fields.map(Json.parse(resource("/fixtures/lobby_responses.json")));
    static final Map<String, Object> CATALOG = Fields.map(Json.parse(resource("/fixtures/command_view.json")));

    /** The recorded answer's {@code data} for a key of responses.json. */
    static Map<String, Object> data(String key) {
        return Fields.map(Fields.map(RESPONSES, key), "data");
    }

    static String resource(String name) {
        try (InputStream in = Lobby.class.getResourceAsStream(name)) {
            if (in == null) throw new IllegalStateException("no resource " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    record Box(String id, String name, String pool) {}

    final Map<String, Box> computers = new LinkedHashMap<>();
    final Map<String, Map<String, Object>> creates = new LinkedHashMap<>();
    final List<String> deleted = new ArrayList<>();
    final Map<String, String> operationComputers = new LinkedHashMap<>();

    Lobby() {
        // One Computer from before, which no cleanup may touch.
        Box old = new Box("8a2d6f4b-1e3c-4b7a-8d9e-5c0f3a6b2e14", "my-api", "web");
        computers.put(old.id(), old);
    }

    @Override
    public synchronized FakeHeaven.Reply apply(FakeHeaven.Seen s) {
        String p = s.path();
        if (p.equals("/v1/command/")) return FakeHeaven.json(200, CATALOG);
        if (p.equals("/v1/computer/create")) return create(s);
        if (p.equals("/v1/operation/")) {
            Map<String, Object> op = new LinkedHashMap<>(Fields.map(data("operations/read"), "operation"));
            op.put("id", s.one("operation"));
            op.put("computer_id", operationComputers.getOrDefault(s.one("operation"), Fields.text(op, "computer_id")));
            return FakeHeaven.ok(Map.of("operation", op));
        }
        if (p.equals("/v1/computer/exec")) return exec(s);
        if (p.equals("/v1/computer/") && s.one("computer") != null) {
            Box b = find(s.one("computer"));
            if (b == null) return notFound(s.one("computer"));
            Map<String, Object> saved = Map.of("id", b.id(), "name", b.name());
            Map<String, Object> view = Map.of("computer", saved, "state", "running", "pool_name", b.pool(),
                    "ssh_dest", b.name() + "@heaven.dev", "url", "https://" + b.name() + ".heaven.dev");
            return FakeHeaven.ok(Map.of("computer", view, "operations", List.of()));
        }
        if (p.equals("/v1/computer/")) {
            List<Object> list = new ArrayList<>();
            Map<String, Object> shape = Fields.map(Fields.list(data("computers/view"), "computers").get(0));
            computers.values().stream().sorted((a, b) -> a.name().compareTo(b.name())).forEach(b -> {
                Map<String, Object> c = new LinkedHashMap<>(shape);
                c.put("id", b.id());
                c.put("name", b.name());
                c.put("pool", b.pool());
                c.put("ssh_dest", b.name() + "@heaven.dev");
                c.put("url", "https://" + b.name() + ".heaven.dev");
                list.add(c);
            });
            return FakeHeaven.ok(Map.of("computers", list, "total", list.size()));
        }
        if (p.equals("/v1/computer/delete")) return delete(s);
        return notFound(p);
    }

    private FakeHeaven.Reply create(FakeHeaven.Seen s) {
        String rid = s.header("Idempotency-Key");
        if (rid != null && creates.containsKey(rid)) return FakeHeaven.ok(creates.get(rid));
        Map<String, Object> body = s.json();
        String name = Fields.str(body, "name");
        for (Box b : computers.values()) {
            if (b.name().equals(name)) {
                return FakeHeaven.refusal(409, Map.of("kind", "conflict", "message", "A Computer named " + name + " already exists."));
            }
        }
        Box box = new Box(UUID.randomUUID().toString(), name, Fields.str(body, "pool") == null ? "web" : Fields.str(body, "pool"));
        computers.put(box.id(), box);
        Map<String, Object> answer = new LinkedHashMap<>(data("computers/create"));
        Map<String, Object> op = new LinkedHashMap<>(Fields.map(answer, "operation"));
        op.put("id", UUID.randomUUID().toString());
        op.put("computer_id", box.id());
        operationComputers.put(Fields.text(op, "id"), box.id());
        answer.put("operation", op);
        answer.put("name", name);
        answer.put("ssh_dest", name + "@heaven.dev");
        answer.put("url", "https://" + name + ".heaven.dev");
        answer.put("request_id", rid);
        creates.put(rid, answer);
        return FakeHeaven.ok(answer);
    }

    private FakeHeaven.Reply exec(FakeHeaven.Seen s) {
        Map<String, Object> body = s.json();
        if (find(Fields.text(body, "computer")) == null) return notFound(Fields.text(body, "computer"));
        String command = Fields.text(body, "command");
        if (command.equals("uname -a")) return FakeHeaven.ok(data("exec/run"));
        if (command.startsWith("exit ")) {
            Map<String, Object> silent = new LinkedHashMap<>();
            silent.put("output", null);
            silent.put("exit_code", Integer.parseInt(command.substring(5).trim()));
            return FakeHeaven.ok(silent);
        }
        return FakeHeaven.ok(Map.of("output", "", "exit_code", 127));
    }

    private FakeHeaven.Reply delete(FakeHeaven.Seen s) {
        List<Object> results = new ArrayList<>();
        for (Object o : Fields.list(s.json(), "computers")) {
            Box b = find(String.valueOf(o));
            if (b == null) return notFound(String.valueOf(o));
            computers.remove(b.id());
            deleted.add(b.id());
            Map<String, Object> op = new LinkedHashMap<>(Fields.map(Fields.map(Fields.list(data("computers/delete"), "results").get(0)), "operation"));
            op.put("computer_id", b.id());
            results.add(Map.of("computer", Map.of("id", b.id(), "name", b.name()), "operation", op));
        }
        Map<String, Object> answer = new LinkedHashMap<>(data("computers/delete"));
        answer.put("results", results);
        answer.put("request_id", s.header("Idempotency-Key"));
        return FakeHeaven.ok(answer);
    }

    private Box find(String nameOrId) {
        for (Box b : computers.values()) {
            if (b.id().equals(nameOrId) || b.name().equals(nameOrId)) return b;
        }
        return null;
    }

    private static FakeHeaven.Reply notFound(String what) {
        return FakeHeaven.refusal(404, Map.of("kind", "not_found", "message", "No Computer " + what + "."));
    }

    /**
     * Serves this lobby on a loopback port and prints its address, for the
     * external consumer check (scripts/check-consumer.sh). It stops when
     * standard input closes.
     */
    public static void main(String[] args) throws IOException {
        Lobby lobby = new Lobby();
        try (FakeHeaven fake = new FakeHeaven().fallback(lobby)) {
            System.out.println(fake.url());
            System.out.flush();
            System.in.readAllBytes();
            System.err.println("lobby: " + fake.paths().size() + " requests; deleted " + lobby.deleted + "; left " + lobby.computers.keySet());
        }
    }
}
