package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Output that is followed: none comes twice, and none is missing without a word. */
@Timeout(20)
class OutputTest {
    /** What each chunk of a stream from {@code after} says, with the requests that it took. */
    private static List<String> follow(FakeHeaven fake, String after) {
        var chunks = new ArrayList<String>();
        fake.client().sandboxes().get("s").result("j").stream(after,
                chunk -> chunks.add(chunk.stdout() + (chunk.truncated() ? "[cut]" : "") + "@" + chunk.next()));
        return chunks;
    }

    private static List<String> afters(FakeHeaven fake) {
        return fake.seen.stream().skip(2).map(r -> String.valueOf(r.one("after"))).toList();
    }

    private static Reply log(String state, String stdout, long next, long printed, Object... more) {
        var log = new ArrayList<Object>(List.of("stdout", stdout, "next", String.valueOf(next), "stdout_bytes", printed, "stderr_bytes", 0));
        log.addAll(Arrays.asList(more));
        return job(state, log.toArray());
    }

    @Test
    void missingOutputIsToldAlsoWhenNothingElseIsLeft() {
        // The rest of a finished command is lost.
        try (var fake = new FakeHeaven(sandbox("running"), job("finished"), log("finished", "", 500, 500, "truncated", true))) {
            assertEquals(List.of("[cut]@500"), follow(fake, "100"));
            assertEquals(3, fake.seen.size());
        }
        // Heaven skips bytes, or ends before all that it counted, and does not say so.
        try (var fake = new FakeHeaven(sandbox("running"), job("running"), log("running", "ab", 10, 10), log("finished", "", 10, 12))) {
            assertEquals(List.of("ab[cut]@10", "[cut]@10"), follow(fake, null));
        }
        // One that is still running says it once, not at every read.
        try (var fake = new FakeHeaven(sandbox("running"), job("running"), log("running", "", 5, 5, "truncated", true),
                log("running", "", 5, 5, "truncated", true), log("finished", "x", 6, 6))) {
            assertEquals(List.of("[cut]@5", "x@6"), follow(fake, null));
        }
        // The result of a followed exec has it as well.
        try (var fake = new FakeHeaven(sandbox("running"), job("running"), log("running", "a", 1, 1), log("finished", "", 9, 9, "truncated", true, "exit_code", 0))) {
            var result = fake.client().sandboxes().get("s").exec("make", new SandboxOptions().onStdout(text -> {}));
            assertEquals(List.of("a", true), List.of(result.stdout(), result.truncated()));
        }
    }

    @Test
    void aCursorThatGoesBackRepeatsNothingAndIsNeverSaved() {
        try (var fake = new FakeHeaven(sandbox("running"), job("running"), log("running", "", 40, 40), log("running", "", 40, 40),
                log("running", "xy", 102, 102), log("finished", "", 102, 102))) {
            // It says once that Heaven has less than was read.
            assertEquals(List.of("[cut]@100", "xy@102"), follow(fake, "100"));
            assertEquals(List.of("100", "100", "100", "102"), afters(fake));
            assertTrue(fake.now >= 0.5, "it asked again without a pause");
        }
        try (var fake = new FakeHeaven(sandbox("running"), job("finished"), log("finished", "", 40, 40))) {
            assertEquals(List.of("[cut]@100"), follow(fake, "100"));
            assertEquals(3, fake.seen.size());
        }
    }

    @Test
    void outputThatWouldComeTwiceEndsTheStream() {
        for (String state : List.of("running", "finished")) {
            for (int back : new int[] {0, 1}) {
                try (var fake = new FakeHeaven(sandbox("running"), job("running"), log("running", "a", 1, 9))) {
                    fake.fallback(r -> log(state, "a", back, 9));
                    var chunks = new ArrayList<String>();
                    var job = fake.client().sandboxes().get("s").result("j");
                    var e = assertThrows(HeavenException.class, () -> job.stream(chunk -> chunks.add(chunk.stdout())));
                    assertEquals(List.of("no_answer", "j"), List.of(e.code(), e.job()));
                    assertEquals(List.of("a"), chunks);
                    assertEquals(4, fake.seen.size());
                }
            }
        }
    }

    @Test
    void noCursorMeansTheStart() {
        for (String start : new String[] {null, ""}) {
            try (var fake = new FakeHeaven(sandbox("running")).fallback(r -> r.path().endsWith("/s") ? sandbox("running") : log("finished", "a", 1, 1))) {
                assertEquals(List.of("a@1"), follow(fake, start));
                assertEquals("a", fake.client().sandboxes().get("s").logs("j", start).stdout());
                assertTrue(fake.seen.stream().allMatch(r -> r.one("after") == null));
            }
        }
        for (String json : List.of("{\"sandbox\":\"s\",\"job\":\"j\"}", "{\"sandbox\":\"s\",\"job\":\"j\",\"after\":null}",
                "{\"sandbox\":\"s\",\"job\":\"j\",\"after\":\"\"}")) {
            assertNull(SandboxJobReference.fromJson(json).after(), json);
        }
    }

    @Test
    void twoProgramsJoinACharacterThatIsCutBetweenThem() {
        byte[] output = "aé".getBytes(StandardCharsets.UTF_8);
        var joined = new ByteArrayOutputStream();
        String saved = null;
        for (int part = 0; part < 2; part++) {
            byte[] bytes = part == 0 ? Arrays.copyOf(output, 2) : Arrays.copyOfRange(output, 2, 3);
            try (var fake = new FakeHeaven(sandbox("running"), job("running"),
                    log(part == 0 ? "running" : "finished", Base64.getEncoder().encodeToString(bytes), part == 0 ? 2 : 3, 3, "encoding", "base64"))) {
                var api = fake.client().sandboxes();
                api.get("s");
                var reference = saved == null ? new SandboxJobReference("s", "j") : SandboxJobReference.fromJson(saved);
                var references = new ArrayList<String>();
                var stop = new IllegalStateException("the program ends here");
                Runnable run = () -> api.attach(reference).stream(reference.after(), chunk -> {
                    joined.writeBytes(chunk.stdoutRaw());
                    references.add(chunk.reference(chunk.next()).toJson());
                    if (chunk.waiting()) throw stop;
                });
                if (part == 0) assertSame(stop, assertThrows(IllegalStateException.class, run::run));
                else run.run();
                saved = references.get(0);
            }
        }
        assertEquals("aé", joined.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aCharacterWhoseEndNeverComesIsShownAsOneThatIsMissing() {
        String cut = Base64.getEncoder().encodeToString(new byte[] {'a', (byte) 0xc3});
        try (var fake = new FakeHeaven(sandbox("running"), job("running"), log("running", cut, 2, 2, "encoding", "base64"), log("finished", "", 2, 2))) {
            assertEquals(List.of("a@2", "\ufffd@2"), follow(fake, null));
        }
    }
}
