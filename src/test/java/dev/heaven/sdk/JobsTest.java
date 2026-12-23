package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The list of a sandbox's commands, and one that is found again. */
@Timeout(20)
class JobsTest {
    private static final String TIME = "2026-12-22T10:00:00Z";

    private static Map<String, Object> page(String... ids) {
        return fields("sandbox", "s", "jobs", List.of(ids).stream().map(id -> fields("job", id, "submitted_at", TIME, "expired", id.equals("old"))).toList());
    }

    private static Reply page(Map<String, Object> page, String next) {
        page.put("next_cursor", next);
        return json(200, page);
    }

    @Test
    void theListReadsEveryPageUntilThereIsNoCursor() {
        // A page can be short or empty and still have one after it. The last has null, or nothing.
        for (var last : List.of(page(page("old"), null), json(200, page("old")))) {
            try (var fake = new FakeHeaven(sandbox("stopped"), page(page("a", "b"), "c1"), page(page(), "c2"), last, page(page("a", "b"), "c1"))) {
                var jobs = fake.client().sandboxes().get("s").jobs().list();
                assertEquals(1, fake.seen.size(), "it read before the loop");
                assertEquals(List.of(new SandboxJobSummary("a", TIME, false), new SandboxJobSummary("b", TIME, false), new SandboxJobSummary("old", TIME, true)),
                        jobs.toList());
                assertEquals(List.of(Map.of("limit", List.of("200")), Map.of("limit", List.of("200"), "cursor", List.of("c1")),
                        Map.of("limit", List.of("200"), "cursor", List.of("c2"))), fake.seen.subList(1, 4).stream().map(Seen::query).toList());
                assertTrue(fake.lines().stream().skip(1).allMatch("GET /v2/sandboxes/s/jobs"::equals), fake.lines().toString());
                assertEquals("a", jobs.iterator().next().id());
                assertEquals(5, fake.seen.size(), "it read a page that nobody asked for");
            }
        }
    }

    @Test
    void aSavedCursorIsWhereTheOutputGoesOnAndNothingRunsAgain() {
        try (var fake = new FakeHeaven(sandbox("running"))) {
            fake.fallback(r -> !r.path().endsWith("/logs") ? job("running", "stdout", "a", "stdout_bytes", 1, "stderr_bytes", 0, "next", "1")
                    : job("finished", "exit_code", 0, "stdout", r.one("after") == null ? "ab" : "b", "stdout_bytes", 2, "stderr_bytes", 0, "next", "2"));
            var box = fake.client().sandboxes().get("web");
            var job = box.jobs().get("j", "1");
            assertSame(box, job.sandbox());
            assertEquals(List.of("GET /v2/sandboxes/web", "GET /v2/sandboxes/s/jobs/j"), fake.lines());
            assertEquals(new SandboxJobReference("s", "j", "1"), job.reference());
            var output = new StringBuilder();
            job.stream(chunk -> {
                output.append(chunk.stdout());
                assertEquals("2", chunk.reference(chunk.next()).after());
            });
            assertEquals("b", output.toString());
            assertEquals("1", fake.last().one("after"));
            // The start is still there for who asks for it, and so it is without a cursor.
            for (Runnable whole : List.<Runnable>of(() -> job.stream(null, chunk -> output.append(chunk.stdout())),
                    () -> box.jobs().get("j").stream(chunk -> output.append(chunk.stdout())),
                    () -> box.jobs().get("j", "").stream(chunk -> output.append(chunk.stdout())))) {
                output.setLength(0);
                whole.run();
                assertEquals("ab", output.toString());
                assertNull(fake.last().one("after"));
            }
            assertNull(box.jobs().get("j", "").reference().after());
            assertTrue(fake.seen.stream().allMatch(r -> r.method().equals("GET")), fake.lines().toString());
        }
    }

    @Test
    void aCommandThatIsFoundAgainIsWaitedForWithAllOfItsOutput() {
        try (var fake = new FakeHeaven(sandbox("running"), job("running"), job("finished", "exit_code", 3, "stdout", "ab", "next", "2"))) {
            var ended = fake.client().sandboxes().get("s").jobs().get("j", "1").waitFor();
            assertEquals(Arrays.asList("finished", 3, "ab"), Arrays.asList(ended.state(), ended.exitCode(), ended.stdout()));
            assertEquals("1", ended.reference().after());
        }
        try (var fake = new FakeHeaven(sandbox("running"), refusal(404, "not_found"))) {
            var jobs = fake.client().sandboxes().get("s").jobs();
            var e = assertThrows(HeavenException.class, () -> jobs.get("old", "1"));
            assertEquals(List.of("not_found", "old"), List.of(e.code(), e.job()));
            assertThrows(IllegalArgumentException.class, () -> jobs.get("../exec"));
            assertEquals(2, fake.seen.size());
        }
    }
}
