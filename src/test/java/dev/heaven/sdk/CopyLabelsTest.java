package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A fork that starts from its original's labels, which Heaven copies. */
class CopyLabelsTest {
    private static Sandbox stopped(FakeHeaven fake) {
        return fake.client().sandboxes().get("s");
    }

    @Test
    void onlyAForkThatAsksForItSendsIt() {
        for (var options : List.of(new SandboxOptions(), new SandboxOptions().copyLabels(false),
                new SandboxOptions().copyLabels(true).copyLabels(false))) {
            try (var fake = new FakeHeaven(sandbox("stopped"), sandbox("running"))) {
                stopped(fake).fork(options);
                assertEquals(Map.of("source_run", "r"), fake.last().json());
            }
        }
        // labels alone are still the complete set, and {} gives none.
        try (var fake = new FakeHeaven(sandbox("stopped"), sandbox("running"))) {
            stopped(fake).fork(new SandboxOptions().labels(Map.of()));
            assertEquals(Map.of("labels", Map.of(), "source_run", "r"), fake.last().json());
        }
        // Heaven copies the original's labels: the SDK reads nothing first.
        var changes = Map.of("stage", "review", "team", "");
        var copied = Map.of("stage", "review", "run", "7");
        try (var fake = new FakeHeaven(sandbox("stopped", "labels", Map.of("team", "web", "run", "7")), sandbox("running", "labels", copied))) {
            var parent = stopped(fake);
            var child = parent.fork(new SandboxOptions().copyLabels(true).labels(changes));
            assertEquals(Map.of("copy_labels", true, "labels", changes, "source_run", "r"), fake.last().json());
            assertEquals(List.of("GET /v2/sandboxes/s", "POST /v2/sandboxes/s/fork"), fake.lines());
            assertEquals(copied, child.labels());
            assertEquals(Map.of("team", "web", "run", "7"), parent.labels());
        }
    }

    @Test
    void aLostAnswerIsAskedForWithTheSameRequestAndKey() {
        try (var fake = new FakeHeaven(sandbox("stopped"), DROP, sandbox("queued", "labels", Map.of("run", "7")),
                sandbox("running", "labels", Map.of("run", "7")))) {
            var child = stopped(fake).fork(new SandboxOptions().copyLabels(true).labels(Map.of("team", "")));
            var forks = fake.seen.stream().filter(r -> r.method().equals("POST")).toList();
            assertEquals(2, forks.size());
            assertEquals(forks.get(0).key(), forks.get(1).key());
            assertTrue(Arrays.equals(forks.get(0).body(), forks.get(1).body()), "the repeat sent another request");
            assertEquals(List.of("running", Map.of("run", "7")), List.of(child.state(), child.labels()));
            assertTrue(fake.seen.stream().noneMatch(r -> r.method().equals("DELETE")));
        }
        // A repeat of one's own with the same key is the same request too.
        var key = Heaven.newIdempotencyKey();
        try (var fake = new FakeHeaven(sandbox("stopped"), sandbox("running"), sandbox("running"))) {
            var parent = stopped(fake);
            parent.fork(new SandboxOptions().copyLabels(true).idempotencyKey(key));
            parent.fork(new SandboxOptions().copyLabels(true).idempotencyKey(key));
            var forks = fake.seen.stream().filter(r -> r.method().equals("POST")).toList();
            assertEquals(List.of(key, key), forks.stream().map(Seen::key).toList());
            assertTrue(Arrays.equals(forks.get(0).body(), forks.get(1).body()));
        }
    }

    @Test
    void noOtherCallTakesIt() {
        try (var fake = new FakeHeaven(sandbox("stopped"))) {
            var box = stopped(fake);
            var copy = new SandboxOptions().copyLabels(true);
            assertThrows(IllegalArgumentException.class, () -> fake.client().sandboxes().create(copy));
            assertThrows(IllegalArgumentException.class, () -> box.start(copy));
            assertThrows(IllegalArgumentException.class, () -> box.resume(copy));
            assertThrows(IllegalArgumentException.class, () -> box.update(copy));
            assertEquals(1, fake.seen.size());
        }
    }
}
