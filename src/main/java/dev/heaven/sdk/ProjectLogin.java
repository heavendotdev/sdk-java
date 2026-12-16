package dev.heaven.sdk;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

// A project selected by the same browser approval as the saved hvn token.
final class ProjectLogin {
    final String host;
    final String token;
    final String project;

    private ProjectLogin(String host, String token, String project) {
        this.host = host;
        this.token = token;
        this.project = project;
    }

    static ProjectLogin read(Map<String, String> env) {
        String error = "Run hvn auth login or set HEAVEN_API_KEY.";
        try {
            String dir = env.get("XDG_CONFIG_HOME");
            if (System.getProperty("os.name").startsWith("Windows")) {
                dir = env.get("LOCALAPPDATA");
            } else if (dir == null || dir.isEmpty()) {
                dir = Path.of(env.getOrDefault("HOME", System.getProperty("user.home")), ".config").toString();
            }
            Path root = Path.of(dir, "heaven");
            if (!root.isAbsolute()) throw new IllegalArgumentException();
            String host;
            try {
                host = Files.readString(root.resolve("hvn-host")).strip();
            } catch (NoSuchFileException e) {
                host = Files.readString(root.resolve("project-host")).strip();
            }
            if (host.contains("..") || !host.matches("[a-zA-Z0-9][a-zA-Z0-9.-]*(:[0-9]+)?")) throw new IllegalArgumentException();
            String domain = env.getOrDefault("HEAVEN_DOMAIN", "");
            if (!domain.isEmpty() && !domain.equals(host)) {
                error = "HEAVEN_DOMAIN differs from your hvn login. Run hvn auth login --host HOST.";
                throw new IllegalArgumentException();
            }
            Path path = root.resolve("sign-in").resolve(host + ".json");
            var session = (Map<?, ?>) Json.parse(Files.readString(path));
            String token = (String) session.get("token");
            String id = (String) session.get("id");
            if (id.isEmpty() || !token.matches("hcli_[A-Za-z0-9_-]+")
                    || !Instant.parse((String) session.get("expires_at")).isAfter(Instant.now())) {
                throw new IllegalArgumentException();
            }
            error = "Run hvn project use to select a project.";
            var selection = (Map<?, ?>) Json.parse(Files.readString(Path.of(path + ".project")));
            String project = (String) selection.get("project");
            if (!id.equals(selection.get("session")) || !project.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
                throw new IllegalArgumentException();
            }
            String wanted = env.getOrDefault("HEAVEN_PROJECT_ID", "");
            if (!wanted.isEmpty() && !wanted.equals(project)) {
                error = "HEAVEN_PROJECT_ID differs from the project selected with hvn project use.";
                throw new IllegalArgumentException();
            }
            return new ProjectLogin(host, token, project);
        } catch (IOException | RuntimeException e) {
            // JSON parser errors may contain the token.
            throw new IllegalArgumentException(error);
        }
    }
}
