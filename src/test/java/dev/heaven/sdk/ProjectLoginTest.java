package dev.heaven.sdk;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class ProjectLoginTest {
    @Test
    void useOnlyTheApprovedProject(@TempDir Path dir) throws IOException {
        var env = new HashMap<>(Map.of("XDG_CONFIG_HOME", dir.toString(), "LOCALAPPDATA", dir.toString()));
        Path root = dir.resolve("heaven");
        Path path = Files.createDirectories(root.resolve("sign-in")).resolve("runtime.example.json");
        Files.writeString(root.resolve("hvn-host"), "runtime.example\n");
        Files.writeString(path, Json.write(Map.of("id", "current", "token", "hcli_fixture", "expires_at", "2099-01-01T00:00:00Z")));
        String project = "11111111-2222-4333-8444-555555555555";
        Files.writeString(Path.of(path + ".project"), Json.write(Map.of("session", "current", "project", project)));
        var client = new Heaven(Heaven.builder(), env);
        var call = new Heaven.Call("GET", "/v2/sandboxes");
        var req = client.httpRequest(call, client.uri(call));
        assertEquals("https://runtime.example/v2/sandboxes?project=" + project, req.uri().toString());
        assertEquals("Bearer hcli_fixture", req.headers().firstValue("Authorization").orElseThrow());
        assertThrows(IllegalArgumentException.class, () -> client.request("GET", "/v2/sandboxes", Map.of("project", "other"), null));
        env.put("HEAVEN_PROJECT_ID", "other");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new Heaven(Heaven.builder(), env)).getMessage().contains("HEAVEN_PROJECT_ID"));
        env.remove("HEAVEN_PROJECT_ID");
        Files.writeString(Path.of(path + ".project"), Json.write(Map.of("session", "old", "project", project)));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new Heaven(Heaven.builder(), env)).getMessage().contains("project use"));
        Files.writeString(path, Json.write(Map.of("id", "current", "token", "hcli_fixture", "expires_at", "2001-01-01T00:00:00Z")));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new Heaven(Heaven.builder(), env)).getMessage().contains("auth login"));
        env.put("HEAVEN_DOMAIN", "other.example");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new Heaven(Heaven.builder(), env)).getMessage().contains("HEAVEN_DOMAIN"));
        env.put("HEAVEN_API_KEY", "explicit");
        assertEquals("https://other.example/v2/sandboxes", new Heaven(Heaven.builder(), env).uri(call).toString());
    }

    @Test
    void sayWhichSystemAndAgentSentIt() {
        String sdk = "heaven-java/" + Heaven.VERSION;
        String system = sdk + " (" + System.getProperty("os.name") + "; " + System.getProperty("os.arch") + "; java/" + Runtime.version().feature();
        assertEquals(List.of(system + "; claude-code)"), about(Map.of("CLAUDECODE", "1", "CURSOR_AGENT", "")));
        assertEquals(List.of(system + ")"), about(Map.of("DO_NOT_TRACK", "0")));
        assertEquals(List.of(sdk, "1"), about(Map.of("CLAUDECODE", "1", "DO_NOT_TRACK", "1")));
    }

    private static List<String> about(Map<String, String> choices) {
        var env = new HashMap<>(choices);
        env.put("HEAVEN_API_KEY", "explicit");
        var client = new Heaven(Heaven.builder(), env);
        var call = new Heaven.Call("GET", "/v2/sandboxes");
        var headers = client.httpRequest(call, client.uri(call)).headers();
        var said = new ArrayList<>(headers.allValues("User-Agent"));
        said.addAll(headers.allValues("DNT"));
        return said;
    }
}
