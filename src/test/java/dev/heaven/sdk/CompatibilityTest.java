package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Queue deadlines and fork labels against a Heaven that does not have them:
 * a site from before them, and a site that has them in front of a
 * controller that does not yet, as during a release.
 */
class CompatibilityTest {
    /** What a site from before them answers, as the lab's older site did. */
    private static Reply unknown(String field) {
        return json(400, Map.of("error", fields("code", "invalid_request", "field", field,
                "message", "Heaven does not know the field " + field + ". This request takes name, size.")));
    }

    /** What a site answers while its controller is older than the request. */
    private static final Reply UPDATING = new Reply(503,
            Json.write(Map.of("error", fields("code", "unavailable", "retry_after_seconds", 30,
                    "message", "Heaven is being updated and cannot do this yet. Send the same request again in a few minutes.")))
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8),
            Map.of("Content-Type", "application/json", "Retry-After", "30"), false, false);

    private record Call(String field, Consumer<Sandbox> send) {}

    @Test
    void anOlderSiteRefusesEachOnceAndNothingIsLeft() {
        try (var fake = new FakeHeaven(unknown("queue_timeout_seconds"))) {
            var e = assertThrows(HeavenException.class, () -> fake.client().sandboxes().create(new SandboxOptions().queueTimeoutSeconds(60)));
            assertEquals(List.of("invalid_request", 400, "queue_timeout_seconds"), List.of(e.code(), e.status(), e.field()));
            // Sent once, and there was no sandbox to delete.
            assertEquals(List.of("POST /v2/sandboxes"), fake.lines());
        }
        for (var c : List.of(
                new Call("queue_timeout_seconds", box -> box.start(new SandboxOptions().queueTimeoutSeconds(60))),
                new Call("queue_timeout_seconds", box -> box.resume(new SandboxOptions().queueTimeoutSeconds(60))),
                new Call("queue_timeout_seconds", box -> box.fork(new SandboxOptions().queueTimeoutSeconds(60))),
                new Call("labels", box -> box.fork(new SandboxOptions().labels(Map.of("team", "web")))),
                new Call("labels", box -> box.fork(new SandboxOptions().labels(Map.of()))))) {
            try (var fake = new FakeHeaven(sandbox("stopped"), unknown(c.field))) {
                var box = fake.client().sandboxes().get("s");
                var e = assertThrows(HeavenException.class, () -> c.send.accept(box));
                assertEquals(List.of(400, c.field), List.of(e.status(), e.field()));
                assertEquals(2, fake.seen.size(), "a refusal was sent again or followed by a delete");
            }
        }
        // Without them, a fork sends no labels, as before.
        try (var fake = new FakeHeaven(sandbox("stopped"), sandbox("running"))) {
            fake.client().sandboxes().get("s").fork();
            assertEquals(Map.of("source_run", "r"), fake.last().json());
        }
    }

    @Test
    void aSiteAheadOfItsControllerIsAskedAgainWithTheSameKeyAndMakesOneSandbox() {
        // The site asks for 30 seconds three times, then the controller has the feature.
        try (var fake = new FakeHeaven(UPDATING, UPDATING, UPDATING, sandbox("queued"), sandbox("running"))) {
            var box = fake.client().sandboxes().create(new SandboxOptions().queueTimeoutSeconds(60));
            assertEquals("running", box.state());
            var posts = fake.seen.stream().filter(r -> r.method().equals("POST")).toList();
            assertEquals(4, posts.size());
            assertEquals(1, posts.stream().map(Seen::key).distinct().count(), "a new key was made");
            assertTrue(posts.stream().allMatch(r -> r.json().equals(Map.of("queue_timeout_seconds", 60))));
            assertTrue(posts.get(3).at() - posts.get(0).at() >= 90, "the SDK did not wait as long as it was asked");
            assertTrue(fake.seen.stream().noneMatch(r -> r.method().equals("DELETE")));
        }
        // When the release takes longer, the error has the key to send again with.
        try (var fake = new FakeHeaven(sandbox("paused")).fallback(r -> UPDATING)) {
            var key = Heaven.newIdempotencyKey();
            var box = fake.client().sandboxes().get("s");
            var e = assertThrows(HeavenException.class, () -> box.resume(new SandboxOptions().queueTimeoutSeconds(60).idempotencyKey(key)));
            assertEquals(List.of("unavailable", 503, key), List.of(e.code(), e.status(), e.idempotencyKey()));
            assertEquals(6, fake.seen.stream().filter(r -> r.method().equals("POST")).count());
            assertTrue(fake.seen.stream().noneMatch(r -> r.method().equals("DELETE")));
        }
    }
}
