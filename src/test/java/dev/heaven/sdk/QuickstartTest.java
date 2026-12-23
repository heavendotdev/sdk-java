package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.Function;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class QuickstartTest {
    @TempDir
    static Path classes;

    @BeforeAll
    static void compile() throws Exception {
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        int status = javac.run(null, null, null, "-Xlint:all", "-Werror", "-d", classes.toString(),
                "-cp", System.getProperty("java.class.path"), "examples/Quickstart.java", "examples/Reconnect.java");
        assertEquals(0, status, "the examples compile");
    }

    @Test
    void theReadmeShowsTheQuickstartAsItIs() throws Exception {
        var program = Files.readString(Path.of("examples/Quickstart.java")).replaceFirst("(?s)/\\*\\*.*?\\*/\n", "");
        assertTrue(Files.readString(Path.of("README.md")).contains("```java\n" + program + "```"));
    }

    /** Run examples/Reconnect.java once. */
    private static void reconnect(FakeHeaven fake, Path file) throws Exception {
        try (var loader = new URLClassLoader(new URL[] {classes.toUri().toURL()}, QuickstartTest.class.getClassLoader())) {
            var follow = loader.loadClass("Reconnect").getDeclaredMethod("follow", Sandboxes.class, Path.class);
            follow.setAccessible(true);
            follow.invoke(null, fake.client(0).sandboxes(), file);
        } catch (InvocationTargetException e) {
            throw (Exception) e.getCause();
        }
    }

    /**
     * A Heaven that knows each sandbox and command by its key. The first
     * answer to every change gets lost after the change was made.
     */
    private static final class Lossy implements Function<Seen, Reply> {
        final Map<String, String> made = new LinkedHashMap<>();
        final Path file;
        final String end;
        /** The state of the sandbox, once it was made. */
        String state = "running";

        Lossy(Path file, String end) {
            this.file = file;
            this.end = end;
        }

        @Override
        public synchronized Reply apply(Seen r) {
            if (!r.method().equals("GET")) {
                String sent = r.line() + new String(r.body(), StandardCharsets.UTF_8);
                String before = made.putIfAbsent(r.key(), sent);
                if (before == null) {
                    if (r.path().endsWith("/resume")) state = "running";
                    if (r.method().equals("DELETE")) state = "deleted";
                    // The key was saved before it was used.
                    boolean saved = Files.exists(file) && read(file).containsValue(r.key().replaceFirst("-(sandbox|command|delete)$", ""));
                    return saved || r.path().endsWith("/resume") ? DROP : raw(400, "the key is not in the file", "text/plain");
                }
                if (!before.equals(sent)) return raw(400, "another request with the same key", "text/plain");
            }
            String job = made.keySet().stream().filter(k -> k.endsWith("-command")).reduce((a, b) -> b).orElse("none");
            if (r.path().endsWith("/exec")) return job("running", "job", job);
            if (r.path().contains("/jobs/")) {
                boolean more = r.path().endsWith("/logs") && r.one("after") == null;
                return job(end, "job", job, "exit_code", Map.of("finished", 0, "cancelled", 143).get(end), "stdout", more ? "1\n" : "", "next", "2",
                        "stdout_bytes", 2, "stderr_bytes", 0);
            }
            return sandbox(state);
        }

        List<String> changes() {
            return made.values().stream().map(sent -> sent.replaceAll("[?{].*", "")).toList();
        }
    }

    private static Properties read(Path file) {
        var run = new Properties();
        try (var in = Files.newBufferedReader(file)) {
            run.load(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return run;
    }

    /** Start the example again after each lost answer, until it ends. Return what it threw. */
    private static List<HeavenException> untilItEnds(FakeHeaven fake, Path file) throws Exception {
        var lost = new ArrayList<HeavenException>();
        for (int i = 0; i < 9; i++) {
            try {
                reconnect(fake, file);
                return lost;
            } catch (HeavenException e) {
                lost.add(e);
                if (!e.outcomeUnknown()) return lost;
            }
        }
        return fail("it never ends");
    }

    @Test
    void theReconnectExampleMakesOneSandboxAndOneCommandAndKeepsWhatDidNotFinish(@TempDir Path folder) throws Exception {
        for (var end : List.of("finished", "cancelled", "unknown")) {
            var file = folder.resolve(end);
            var heaven = new Lossy(file, end);
            try (var fake = new FakeHeaven().fallback(heaven)) {
                var lost = untilItEnds(fake, file);
                boolean finished = end.equals("finished");
                assertEquals(end.equals("cancelled") ? 2 : 3, lost.size(), end + lost);
                if (end.equals("unknown")) assertEquals("job_failed", lost.get(2).code());
                var changes = new ArrayList<>(List.of("POST /v2/sandboxes", "POST /v2/sandboxes/s/exec"));
                if (finished) changes.add("DELETE /v2/sandboxes/s");
                assertEquals(changes, heaven.changes(), end);
                assertTrue(heaven.made.values().iterator().next().contains("\"stop_after_seconds\":600"));
                assertEquals(!finished, Files.exists(file), end);
                if (!finished) {
                    assertEquals("2", SandboxJobReference.fromJson(read(file).getProperty("job")).after());
                    // Looking again deletes nothing and starts nothing.
                    untilItEnds(fake, file);
                    assertEquals(changes, heaven.changes(), end);
                    continue;
                }
                // A new run has a new key, and so a sandbox of its own.
                heaven.state = "running";
                untilItEnds(fake, file);
                assertEquals(2, heaven.changes().stream().filter("POST /v2/sandboxes"::equals).count());
            }
        }
    }

    @Test
    void theReconnectExampleBoundsAResumeAndTakesNoOtherFile(@TempDir Path folder) throws Exception {
        var file = folder.resolve("run");
        var heaven = new Lossy(file, "finished");
        try (var fake = new FakeHeaven().fallback(heaven)) {
            assertThrows(HeavenException.class, () -> reconnect(fake, file)); // The create.
            heaven.state = "paused";
            untilItEnds(fake, file);
            var resumes = fake.seen.stream().filter(r -> r.path().endsWith("/resume")).map(Seen::json).distinct().toList();
            assertEquals(List.of(Map.of("stop_after_seconds", 600)), resumes);
        }
        Files.writeString(file, new SandboxJobReference("shared", "j").toJson());
        try (var fake = new FakeHeaven()) {
            assertThrows(IOException.class, () -> reconnect(fake, file));
            assertEquals(0, fake.seen.size());
            assertTrue(Files.exists(file));
        }
    }
}
