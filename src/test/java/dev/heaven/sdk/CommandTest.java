package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** What a command takes, what it prints and how it ends. */
class CommandTest {
    private static SandboxOptions options() {
        return new SandboxOptions();
    }

    private static List<Seen> posts(FakeHeaven fake) {
        synchronized (fake.seen) {
            return fake.seen.stream().filter(r -> r.method().equals("POST")).toList();
        }
    }

    @Test
    void aCommandGetsItsFolderVariablesAndInput() {
        try (var fake = new FakeHeaven(sandbox("running"), job("finished", "exit_code", 0), job("finished", "exit_code", 0))) {
            var box = fake.client().sandboxes().get("s");
            box.exec("cat", options().cwd("/work/app").env(Map.of("CI", "1")).stdin("hello\n"));
            assertEquals(Map.of("command", "cat", "cwd", "/work/app", "env", Map.of("CI", "1"), "stdin", "hello\n", "wait_seconds", 1),
                    fake.last().json());
            box.exec("cat", options().stdin(new byte[] {-1, 0}));
            assertEquals(Map.of("command", "cat", "stdin", "/wA=", "encoding", "base64", "wait_seconds", 1), fake.last().json());
        }
    }

    @Test
    void bashReadsEachArgumentExactlyAsItIs() throws Exception {
        var words = List.of("", " ", "a b", "it's", "''", "\"", "$HOME", "`id`", "$(id)", "*", "~", "\\", "\\n", "a\nb", "\t", "!", "#x", "-n",
                "--", "a=b", "{a,b}", ";", "&&", ">x", "é", "\u0001");
        var argv = new ArrayList<>(List.of("printf", "%s\\0"));
        argv.addAll(words);
        assertEquals(String.join("\0", words) + "\0", bash(Sandbox.quoted(argv), 0));
        assertEquals("", bash(Sandbox.quoted(List.of("true")), 0));
        // No program has an empty name, and bash's own words are not special either.
        for (String none : List.of("", "if", "a=b", "no such program")) bash(Sandbox.quoted(List.of(none)), 127);
    }

    private static String bash(String command, int status) throws Exception {
        var process = new ProcessBuilder("bash", "-c", command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(status, process.waitFor(), command);
        return out;
    }

    @Test
    void execArgvIsAnExecWithTheSameOptions() {
        try (var fake = new FakeHeaven(sandbox("running"), job("finished", "exit_code", 0))) {
            var box = fake.client().sandboxes().get("s");
            assertEquals(0, box.execArgv(List.of("echo", "it's"), options().cwd("/tmp").idempotencyKey("j")).exitCode());
            assertEquals(Map.of("command", "'echo' 'it'\\''s'", "cwd", "/tmp", "wait_seconds", 1), fake.last().json());
            assertEquals("j", fake.last().key());
            for (var bad : List.of(List.<String>of(), List.of("a\0b"), Arrays.asList("echo", null))) {
                assertThrows(IllegalArgumentException.class, () -> box.execArgv(bad));
            }
            assertEquals(2, fake.seen.size());
        }
    }

    @Test
    void liveOutputOutlastsALostConnectionWithNothingMissingDoubledOrRunTwice() {
        byte[] output = "héllo wörld".getBytes(StandardCharsets.UTF_8);
        var lost = new AtomicInteger(30);
        try (var fake = new FakeHeaven(sandbox("running"))) {
            fake.fallback(r -> {
                if (r.method().equals("POST")) return job("running");
                int at = Integer.parseInt(r.one("after") == null ? "0" : r.one("after").split("\\.")[0]);
                if (at == 4 && lost.getAndDecrement() > 0) return DROP;
                // Through the middle of a character.
                byte[] part = Arrays.copyOfRange(output, at, Math.min(at + 2, output.length));
                return job(at + 2 < output.length ? "running" : "finished", "encoding", "base64", "next", (at + part.length) + ".0",
                        "stdout", Base64.getEncoder().encodeToString(part), "stdout_bytes", output.length, "stderr_bytes", 0, "exit_code", 3);
            });
            var live = new StringBuilder();
            var result = fake.client().sandboxes().get("s").exec("make", options().cwd("/work/app").env(Map.of("CI", "1"))
                    .stdin(new byte[] {-1}).onStdout(live::append));
            assertEquals(List.of("héllo wörld", "héllo wörld", 3), List.of(live.toString(), result.stdout(), result.exitCode()));
            assertEquals(1, posts(fake).size());
            assertEquals(Map.of("command", "make", "cwd", "/work/app", "env", Map.of("CI", "1"), "stdin", "/w==", "encoding", "base64"),
                    posts(fake).get(0).json());
            assertTrue(fake.seen.stream().skip(2).allMatch(r -> "20".equals(r.one("wait_seconds"))), "a read was not held");
        }
    }

    @Test
    void liveOutputGivesUpAfterFiveMinutesWithoutAnAnswerAndNeedsTheWait() {
        try (var fake = new FakeHeaven(sandbox("running"))) {
            fake.fallback(r -> r.path().endsWith("/logs") ? DROP : job("running"));
            var box = fake.client().sandboxes().get("s");
            var e = assertThrows(HeavenException.class, () -> box.exec("make", options().onStdout(System.out::print)));
            assertEquals(List.of("no_answer", "j"), List.of(e.code(), e.job()));
            assertTrue(fake.now >= 300 && fake.now < 320, "gave up after " + fake.now);
            int sent = fake.seen.size();
            assertThrows(IllegalArgumentException.class, () -> box.exec("make", options().wait(false).onStdout(System.out::print)));
            assertEquals(sent, fake.seen.size());
        }
    }

    @Test
    void aCallbackThatThrowsEndsTheWaitAndLeavesTheCommandRunning() {
        try (var fake = new FakeHeaven(sandbox("running"), job("running"), job("running", "stdout", "a", "next", "1.0"))) {
            fake.fallback(r -> job("running", "next", "1.0"));
            var box = fake.client().sandboxes().get("s");
            var e = assertThrows(IllegalStateException.class, () -> box.exec("make", options().onStdout(text -> {
                throw new IllegalStateException(text);
            })));
            assertEquals("a", e.getMessage());
            assertEquals(3, fake.seen.size());
            assertTrue(fake.seen.stream().noneMatch(r -> r.path().endsWith("/cancel") || r.method().equals("DELETE")));
        }
    }

    @Test
    void aLongOutputIsReadWholeAndACancelledCommandIsNoError() {
        try (var fake = new FakeHeaven(sandbox("running"), job("finished", "exit_code", 0, "stdout", "a[...]d", "truncated", true),
                job("finished", "exit_code", 0, "stdout", "ab", "next", "2", "stdout_bytes", 9, "stderr_bytes", 0),
                job("finished", "exit_code", 0, "stdout", "cdefghi", "next", "9", "stdout_bytes", 9, "stderr_bytes", 0),
                job("running"), job("running"), job("cancelled"))) {
            var box = fake.client().sandboxes().get("s");
            var result = box.exec("make");
            assertEquals("abcdefghi", result.stdout());
            assertFalse(result.truncated());
            assertEquals(List.of("GET /v2/sandboxes/s/jobs/j/logs?wait_seconds=20"), fake.lines().subList(2, 4).stream().distinct().toList());
            assertEquals("cancelled", box.exec("sleep 9", options().wait(false)).cancel(options().force(true)).state());
            assertEquals(List.of("POST /v2/sandboxes/s/jobs/j/cancel", "GET /v2/sandboxes/s/jobs/j?wait_seconds=20"), fake.lines().subList(5, 7));
            assertEquals(Map.of("force", true, "wait_seconds", 20), fake.seen.get(5).json());
        }
        // Output that cannot be read whole keeps the part that the result has.
        try (var fake = new FakeHeaven(sandbox("running"), job("finished", "exit_code", 0, "stdout", "a[...]d", "truncated", true),
                refusal(403, "permission_missing", "permission", "logs"))) {
            var result = fake.client().sandboxes().get("s").exec("make");
            assertEquals(List.of("a[...]d", true), List.of(result.stdout(), result.truncated()));
        }
    }

    @Test
    void aCommandThatReachedItsTimeLimitSaysSoWhateverItsExitCodeIs() {
        var why = Map.of("code", "execution_timeout", "message", "The command reached its time limit.");
        // It ended well on the signal, or was killed by it.
        for (Integer code : List.of(0, 143, 137)) {
            var ended = job("cancelled", "reason", why, "exit_code", code, "stdout", "ok\n", "stdout_bytes", 3, "stderr_bytes", 0, "next", "3");
            try (var fake = new FakeHeaven(sandbox("running")).fallback(r -> r.path().endsWith("/exec")
                    && !r.json().containsKey("wait_seconds") ? job("running") : ended)) {
                var box = fake.client().sandboxes().get("s");
                var limit = options().executionTimeoutSeconds(300);
                var live = new StringBuilder();
                for (var job : List.of(box.exec("make", limit), box.execArgv(List.of("make"), limit),
                        box.exec("make", options().executionTimeoutSeconds(300).onStdout(live::append)),
                        box.exec("make", options().executionTimeoutSeconds(300).wait(false)).waitFor(), box.jobs().get("j").waitFor(), box.result("j"))) {
                    assertEquals(List.of("cancelled", "execution_timeout", code, "ok\n"), List.of(job.state(), job.reason().code(), job.exitCode(), job.stdout()));
                }
                assertEquals("ok\n", live.toString());
                assertEquals(4, posts(fake).size());
                assertTrue(posts(fake).stream().allMatch(r -> Integer.valueOf(300).equals(r.json().get("execution_timeout_seconds"))));
            }
        }
        // Only without an exit code is there no result to return, as for any other command.
        try (var fake = new FakeHeaven(sandbox("running"), job("cancelled", "reason", why))) {
            var e = assertThrows(SandboxFailedException.class, () -> fake.client().sandboxes().get("s").exec("make", options().executionTimeoutSeconds(1)));
            assertEquals(List.of("job_failed", "execution_timeout"), List.of(e.code(), e.command().reason().code()));
        }
        for (long none : new long[] {0, -1}) assertThrows(IllegalArgumentException.class, () -> options().executionTimeoutSeconds(none));
    }

    @Test
    void aCancelCanReturnAtOnce() {
        try (var fake = new FakeHeaven(sandbox("running"), job("running"), job("running"))) {
            var job = fake.client().sandboxes().get("s").exec("sleep 9", options().wait(false));
            assertEquals("running", job.cancel(options().wait(false)).state());
            assertEquals(Map.of("force", false), fake.last().json());
            assertThrows(IllegalArgumentException.class, () -> job.cancel(options().cwd("/")));
        }
    }

    @Test
    void aStreamKeepsACharacterThatAReadCutInTwo() {
        byte[] e = "é".getBytes(StandardCharsets.UTF_8);
        try (var fake = new FakeHeaven(sandbox("running"), job("running"),
                job("running", "encoding", "base64", "stdout", Base64.getEncoder().encodeToString(new byte[] {'a', e[0]}), "next", "2.0"),
                job("finished", "encoding", "base64", "stdout", Base64.getEncoder().encodeToString(new byte[] {e[1], 'b'}), "next", "4.0",
                        "stdout_bytes", 4, "stderr_bytes", 0))) {
            var chunks = new ArrayList<String>();
            fake.client().sandboxes().get("s").exec("cmd", options().wait(false)).stream(chunk -> chunks.add(chunk.stdout()));
            assertEquals(List.of("a", "éb"), chunks);
            // A stream from the start ends when all that was printed is read.
            assertEquals(4, fake.seen.size());
        }
    }

    @Test
    void anOptionThatACallHasNoUseForIsRefusedBeforeAnythingIsSent() {
        try (var fake = new FakeHeaven(sandbox("running"))) {
            var api = fake.client().sandboxes();
            var box = api.get("s");
            for (var wrong : List.of(options().cwd("/work"), options().env(Map.of()), options().stdin("x"), options().force(true),
                    options().onStdout(System.out::print), options().onStderr(System.out::print))) {
                assertThrows(IllegalArgumentException.class, () -> api.create(wrong));
                assertThrows(IllegalArgumentException.class, () -> box.stop(wrong));
                assertThrows(IllegalArgumentException.class, () -> box.fork(wrong));
            }
            assertThrows(IllegalArgumentException.class, () -> box.exec("true", options().force(true)));
            assertThrows(IllegalArgumentException.class, () -> box.exec("true", options().labels(Map.of())));
            assertEquals(1, fake.seen.size());
        }
    }

    @Test
    void aWaitForACommandEndsOnTimeWithTheCommandAsItWasLastSeen() {
        try (var fake = new FakeHeaven(sandbox("running")).fallback(r -> job("running"))) {
            var box = fake.client().sandboxes().get("s");
            var e = assertThrows(SandboxTimeoutException.class,
                    () -> box.exec("sleep 9", options().onStdout(System.out::print).timeout(Duration.ofSeconds(2))));
            assertEquals(List.of("running", "j"), List.of(e.command().state(), e.job()));
            assertEquals(2, fake.now, 0.3);
            assertTrue(fake.seen.stream().noneMatch(r -> r.path().endsWith("/cancel")));
        }
    }
}
