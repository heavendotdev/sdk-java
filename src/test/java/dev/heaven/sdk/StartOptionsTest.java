package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** How long a start may wait in Heaven's queue, its idle timeout and the labels of a fork. */
class StartOptionsTest {
    private static final Map<String, String> EXPIRED = Map.of("code", "queue_expired",
            "message", "There was no room in time. Nothing started and nothing was charged.");

    private static SandboxOptions options() {
        return new SandboxOptions();
    }

    private record Start(String action, Function<Sandbox, Sandbox> send, Map<String, Object> body) {}

    @Test
    void eachStartSendsItsQueueAndIdleTimeoutsOnlyWhenSet() {
        try (var fake = new FakeHeaven(sandbox("running"))) {
            fake.client().sandboxes().create(options().queueTimeoutSeconds(30).idleTimeoutSeconds(0));
            assertEquals(Map.of("queue_timeout_seconds", 30, "idle_timeout_seconds", 0), fake.last().json());
        }
        try (var fake = new FakeHeaven(sandbox("running"))) {
            fake.client().sandboxes().create();
            assertEquals(Map.of(), fake.last().json());
        }
        var set = options().queueTimeoutSeconds(86400).idleTimeoutSeconds(600);
        for (var s : List.of(
                new Start("start", box -> box.start(set), Map.of("queue_timeout_seconds", 86400, "idle_timeout_seconds", 600)),
                new Start("resume", box -> box.resume(set), Map.of("queue_timeout_seconds", 86400, "idle_timeout_seconds", 600)),
                new Start("fork", box -> box.fork(set), Map.of("queue_timeout_seconds", 86400, "idle_timeout_seconds", 600, "source_run", "r")),
                new Start("start", Sandbox::start, Map.of()),
                new Start("resume", Sandbox::resume, Map.of()),
                new Start("fork", Sandbox::fork, Map.of("source_run", "r")))) {
            try (var fake = new FakeHeaven(sandbox("stopped"), sandbox("running"))) {
                s.send.apply(fake.client().sandboxes().get("s"));
                assertEquals("POST /v2/sandboxes/s/" + s.action, fake.last().line());
                assertEquals(s.body, fake.last().json());
            }
        }
    }

    @Test
    void aForkGetsExactlyTheLabelsItAsksForAndNoneWithoutThem() {
        for (var labels : List.of(Map.of("run", "7", "team", "web"), Map.<String, String>of())) {
            try (var fake = new FakeHeaven(sandbox("stopped", "labels", Map.of("run", "6")), sandbox("running", "labels", labels))) {
                var parent = fake.client().sandboxes().get("s");
                var child = parent.fork(options().labels(labels).name("copy"));
                assertEquals(Map.of("name", "copy", "labels", labels, "source_run", "r"), fake.last().json());
                assertEquals(labels, child.labels());
                // The original as it was read is unchanged.
                assertEquals(Map.of("run", "6"), parent.labels());
            }
        }
        try (var fake = new FakeHeaven(sandbox("stopped"), sandbox("running"))) {
            fake.client().sandboxes().get("s").fork(options().name("copy"));
            assertFalse(fake.last().json().containsKey("labels"));
        }
    }

    @Test
    void anOptionThatAStartHasNoUseForIsRefused() {
        try (var fake = new FakeHeaven(sandbox("running"))) {
            var box = fake.client().sandboxes().get("s");
            assertThrows(IllegalArgumentException.class, () -> box.stop(options().queueTimeoutSeconds(5)));
            assertThrows(IllegalArgumentException.class, () -> box.pause(options().labels(Map.of())));
            assertThrows(IllegalArgumentException.class, () -> box.start(options().labels(Map.of())));
            assertThrows(IllegalArgumentException.class, () -> box.resume(options().discardMemory(true)));
            assertThrows(IllegalArgumentException.class, () -> box.update(options().queueTimeoutSeconds(5)));
            assertEquals(1, fake.seen.size());
        }
    }

    @Test
    void aStartThatExpiredInTheQueueSaysSoAndIsNotATimeout() {
        // A new sandbox that never started has nothing to delete.
        try (var fake = new FakeHeaven(sandbox("queued"), sandbox("queued"), sandbox("failed", "reason", EXPIRED))) {
            var e = assertThrows(SandboxFailedException.class, () -> fake.client().sandboxes().create(options().queueTimeoutSeconds(2)));
            assertEquals(List.of("failed", "queue_expired"), List.of(e.state(), e.sandbox().reason().code()));
            assertTrue(e.getMessage().contains("nothing was charged"), e.getMessage());
            assertTrue(fake.seen.stream().noneMatch(r -> r.method().equals("DELETE")));
        }
        // A saved sandbox stays as it was.
        for (var s : List.of(new Start("start", box -> box.start(options().queueTimeoutSeconds(2)), Map.of()),
                new Start("resume", box -> box.resume(options().queueTimeoutSeconds(2)), Map.of()))) {
            String saved = s.action.equals("start") ? "stopped" : "paused";
            try (var fake = new FakeHeaven(sandbox(saved), sandbox("queued"), sandbox(saved, "reason", EXPIRED))) {
                var e = assertThrows(SandboxFailedException.class, () -> s.send.apply(fake.client().sandboxes().get("s")));
                assertEquals(List.of(saved, "queue_expired"), List.of(e.state(), e.sandbox().reason().code()));
                assertEquals(3, fake.seen.size());
            }
        }
        // When the caller stops waiting first, that is a timeout, and the start stays queued.
        try (var fake = new FakeHeaven(sandbox("stopped"), sandbox("queued")).fallback(r -> sandbox("queued"))) {
            var box = fake.client().sandboxes().get("s");
            var e = assertThrows(SandboxTimeoutException.class,
                    () -> box.start(options().queueTimeoutSeconds(600).timeout(Duration.ofSeconds(3))));
            assertEquals("queued", e.sandbox().state());
            assertTrue(fake.seen.stream().noneMatch(r -> r.method().equals("DELETE") || r.path().endsWith("/cancel")));
        }
    }
}
