package dev.heaven.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The fixtures and the SDK's own routes are the lobby's: a change to the
 * catalog or its recorded answers fails here until the fixtures are taken
 * again. Skipped outside the heaven-infra repository.
 */
class LobbyContractTest {
    static final Path REPO = Path.of("../..").toAbsolutePath().normalize();

    static Map<String, Object> read(String path) throws IOException {
        Path p = REPO.resolve(path);
        assumeTrue(Files.exists(REPO.resolve("tests/api_routes.json")), "outside the heaven-infra repository");
        return Fields.map(Json.parse(Files.readString(p, StandardCharsets.UTF_8)));
    }

    @Test
    void theAnswersAreTheLobbys() throws IOException {
        Map<String, Object> generated = read("web/apps/docs/generated/responses.json");
        for (Map.Entry<String, Object> e : Lobby.RESPONSES.entrySet()) {
            assertEquals(generated.get(e.getKey()), e.getValue(), e.getKey());
        }
    }

    @Test
    void theRoutesAndRequestIdsAreTheCatalogs() throws IOException {
        Map<String, Object> routes = read("tests/api_routes.json");
        Map<String, Object> takesId = read("internal/commandinput/request_id_commands.json");
        for (Object o : Fields.list(Fields.map(Lobby.CATALOG, "data"), "commands")) {
            Map<String, Object> entry = Fields.map(o);
            String name = Fields.text(entry, "name");
            assertEquals(routes.get(name), entry.get("route"), name);
            assertEquals(Boolean.TRUE.equals(takesId.get(name)), Heaven.takesRequestId(entry), name);
        }
        // The routes the typed methods send to, and whether they send a request ID.
        Map<String, List<Object>> typed = Map.of(
                "view", List.of("GET", "/v1/computer/", false),
                "create", List.of("POST", "/v1/computer/create", true),
                "delete", List.of("POST", "/v1/computer/delete", true),
                "exec", List.of("POST", "/v1/computer/exec", false),
                "operation view", List.of("GET", "/v1/operation/", false),
                "command view", List.of("GET", "/v1/command/", false));
        typed.forEach((name, want) -> {
            Map<String, Object> route = Fields.map(routes, name);
            assertEquals(want.get(0), route.get("method"), name);
            assertEquals(want.get(1), route.get("path"), name);
            assertEquals(want.get(2), Boolean.TRUE.equals(takesId.get(name)), name);
        });
    }

    @Test
    void execsOutputMayBeNullAndItsExitCodeIsRequired() throws IOException {
        Map<String, Object> guest = Fields.map(Fields.map(Fields.map(read("docs/openapi.json"), "components"), "schemas"), "GuestOutput");
        assertEquals(List.of("string", "null"), Fields.map(Fields.map(guest, "properties"), "output").get("type"));
        assertEquals(List.of("output", "exit_code"), guest.get("required"));
    }
}
