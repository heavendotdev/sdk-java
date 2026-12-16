package dev.heaven.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Compile both examples as a consumer would and exercise the legacy Computer lifecycle. */
class QuickstartTest {
    static Method run;

    @BeforeAll
    static void compile(@TempDir Path out) throws Exception {
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        int status = javac.run(null, null, null, "-Xlint:all", "-Werror", "-d", out.toString(),
                "-cp", System.getProperty("java.class.path"), Path.of("examples/Quickstart.java").toString(),
                Path.of("examples/LegacyComputers.java").toString());
        assertEquals(0, status, "both examples compile");
        URLClassLoader loader = new URLClassLoader(new URL[] {out.toUri().toURL()}, QuickstartTest.class.getClassLoader());
        run = loader.loadClass("LegacyComputers").getMethod("run", Heaven.class, String.class, String.class, boolean.class, PrintStream.class);
    }

    static Heaven client(FakeHeaven fake) {
        return Heaven.builder().apiKey("heaven1-test-key").baseUrl(fake.url()).build();
    }

    @Test
    void itCreatesRunsAndDeletesOnlyWhatItMade() throws Exception {
        Lobby lobby = new Lobby();
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        try (FakeHeaven fake = new FakeHeaven().fallback(lobby)) {
            int status = (int) run.invoke(null, client(fake), "first-box", "web", false, new PrintStream(text, true, StandardCharsets.UTF_8));
            assertEquals(0, status);
            assertEquals(List.of("/v1/computer/create", "/v1/operation/", "/v1/computer/exec", "/v1/computer/delete"), fake.paths());
        }
        String out = text.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("exit 0: Linux my-site"), out);
        assertEquals(1, lobby.deleted.size());
        assertEquals(List.of("my-api"), lobby.computers.values().stream().map(Lobby.Box::name).toList(), "the Computer from before is left");
    }

    @Test
    void aNameAlreadyTakenDeletesNothing() {
        Lobby lobby = new Lobby();
        try (FakeHeaven fake = new FakeHeaven().fallback(lobby)) {
            InvocationTargetException e = assertThrows(InvocationTargetException.class,
                    () -> run.invoke(null, client(fake), "my-api", "web", false, new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)));
            assertTrue(((HeavenException) e.getCause()).is(HeavenException.CONFLICT));
            assertEquals(List.of("/v1/computer/create"), fake.paths());
        }
        assertTrue(lobby.deleted.isEmpty());
        assertFalse(lobby.computers.isEmpty());
    }

    @Test
    void theExampleIsWhereTheReadmeSays() {
        assertTrue(Files.exists(Path.of("examples/Quickstart.java")));
    }
}
