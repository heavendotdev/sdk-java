package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** When a sandbox last restarted from the inside, and the warnings beside it. */
class RestartTest {
    private static final String AT = "2026-12-22T14:02:05.123Z";

    private static Map<String, String> reason(String code) {
        return Map.of("code", code, "message", "It says why.");
    }

    @Test
    void aSiteWithoutTheFieldMeansNoKnownRestart() {
        try (var fake = new FakeHeaven(sandbox("running"), sandbox("running"),
                json(200, Map.of("sandboxes", List.of(fields("sandbox", "s", "state", "running")))))) {
            var api = fake.client().sandboxes();
            assertNull(api.get("s").restartedAt());
            assertNull(api.getRun("r").restartedAt());
            assertNull(api.list().get(0).restartedAt());
        }
        try (var fake = new FakeHeaven(sandbox("running", "restarted_at", null))) {
            assertNull(fake.client().sandboxes().get("s").restartedAt());
        }
    }

    @Test
    void everyReadShowsTheRestartAndItsReason() {
        Object[] restarted = {"restarted_at", AT, "reason", reason("restarted_inside")};
        try (var fake = new FakeHeaven(sandbox("running", restarted), sandbox("running", restarted),
                json(200, Map.of("sandboxes", List.of(fields("sandbox", "s", "state", "running", "restarted_at", AT)))))) {
            var api = fake.client().sandboxes();
            var box = api.get("s");
            assertEquals(List.of(AT, "restarted_inside"), List.of(box.restartedAt(), box.reason().code()));
            assertEquals(AT, api.getRun("r").restartedAt());
            assertEquals(AT, api.list().get(0).restartedAt());
        }
    }

    @Test
    void aWarningWhileItRunsEndsNoWaitAndSendsNothingAgain() {
        for (String code : List.of("restarted_inside", "not_responding", "node_not_responding")) {
            try (var fake = new FakeHeaven(sandbox("queued"), sandbox("running", "reason", reason(code)))) {
                var box = fake.client().sandboxes().create();
                assertEquals(List.of("running", code), List.of(box.state(), box.reason().code()));
                assertEquals(List.of("POST /v2/sandboxes", "GET /v2/runs/r?wait_seconds=20"), fake.lines(), code);
            }
            try (var fake = new FakeHeaven(sandbox("stopped"), sandbox("queued"), sandbox("running", "reason", reason(code)))) {
                var box = fake.client().sandboxes().get("s").start();
                assertEquals("running", box.state());
                assertEquals(1, fake.seen.stream().filter(r -> r.method().equals("POST")).count(), code);
            }
        }
        // A stop waits for a node that does not answer, and is sent once.
        Object[] silent = {"reason", reason("node_not_responding")};
        try (var fake = new FakeHeaven(sandbox("running"), sandbox("stopping", silent), sandbox("stopping", silent), sandbox("stopped"))) {
            var box = fake.client().sandboxes().get("s").stop();
            assertEquals("stopped", box.state());
            assertEquals(1, fake.seen.stream().filter(r -> r.method().equals("POST")).count());
            assertTrue(fake.seen.stream().noneMatch(r -> r.method().equals("DELETE")));
        }
    }

    @Test
    void theNextRunBeginsWithoutOne() {
        try (var fake = new FakeHeaven(sandbox("running", "restarted_at", AT), sandbox("stopped", "restarted_at", AT),
                sandbox("queued", "run", "r2", "restarted_at", null), sandbox("running", "run", "r2", "restarted_at", null),
                sandbox("paused", "run", "r2"), sandbox("running", "run", "r3", "restarted_at", null))) {
            var box = fake.client().sandboxes().get("s");
            assertEquals(AT, box.restartedAt());
            box = box.stop();
            assertEquals(AT, box.restartedAt(), "a stopped run still says when it restarted");
            box = box.start();
            assertNull(box.restartedAt());
            assertEquals("r2", box.run());
            // A pause and resume is no restart.
            assertNull(box.pause().resume().restartedAt());
        }
    }
}
