package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** What the SDK sends again, and what it does not. */
class HeavenTest {
    private record Trouble(String name, Reply reply, int asked) {}

    @Test
    void passingTroubleIsSentAgainFiveTimesWithTheSameKey() {
        for (var t : List.of(
                new Trouble("a busy sandbox", refusal(409, "sandbox_busy", "retry_after_seconds", 1), 1),
                new Trouble("a restart", refusal(503, "unavailable", "retry_after_seconds", 2), 2),
                new Trouble("too many starts", refusal(429, "too_many_starts", "retry_after_seconds", 60, "limit", 60), 60),
                new Trouble("a proxy without Heaven", raw(502, "<html>Bad gateway</html>", "text/html"), 0),
                new Trouble("a lost connection", DROP, 0),
                new Trouble("an answer that was cut short", cutShort("{\"sandbox\":\"s\""), 0))) {
            try (var fake = new FakeHeaven(t.reply, t.reply, t.reply, t.reply, t.reply).fallback(r -> sandbox("running"))) {
                assertEquals("running", fake.client().sandboxes().create(new SandboxOptions().name("web")).state(), t.name);
                assertEquals(6, fake.seen.size(), t.name);
                assertEquals(1, fake.seen.stream().map(Seen::key).distinct().count(), t.name);
                assertEquals(List.of(Map.of("name", "web")), fake.seen.stream().map(Seen::json).distinct().toList(), t.name);
                for (int i = 0; i < 5; i++) {
                    double step = Math.min(0.5 * (1 << i), 5);
                    double waited = fake.seen.get(i + 1).at() - fake.seen.get(i).at() - t.asked;
                    assertTrue(waited >= step / 2 - 0.002 && waited <= step * 1.5 + 0.002, t.name + " waited " + waited);
                }
            }
            try (var fake = new FakeHeaven().fallback(r -> t.reply)) {
                var api = fake.client().sandboxes();
                var e = assertThrows(HeavenException.class, () -> api.create(new SandboxOptions().idempotencyKey("mine")), t.name);
                assertEquals("mine", e.idempotencyKey(), t.name);
                assertEquals(6, fake.seen.size(), t.name);
            }
        }
    }

    @Test
    void aRequestThatTimesOutIsSentAgain() throws IOException {
        try (var silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress()); var fake = new FakeHeaven()) {
            var client = Heaven.builder().apiKey("k").baseUrl("http://127.0.0.1:" + silent.getLocalPort())
                    .requestTimeout(Duration.ofMillis(10)).build();
            client.clock = fake.clock();
            var e = assertThrows(HeavenException.class, () -> client.sandboxes().list());
            assertEquals("Heaven did not answer in time. Try again in a moment.", e.getMessage());
            assertEquals("no_answer", e.code());
            assertTrue(fake.now > 1.7);
        }
    }

    @Test
    void aRefusalIsThrownAtOnceWithItsDetails() {
        try (var fake = new FakeHeaven(
                refusal(402, "insufficient_credit", "missing_micros", 10_000),
                refusal(403, "permission_missing", "permission", "create"),
                refusal(409, "wrong_state", "state", "paused", "run", "r"),
                refusal(503, "unavailable", "retry_after_seconds", 61),
                raw(403, "<html>Blocked</html>", "text/html"))) {
            var api = fake.client().sandboxes();
            var e = assertThrows(HeavenException.class, api::create);
            assertEquals(List.of("insufficient_credit", 402, 10_000L), List.of(e.code(), e.status(), e.missingMicros()));
            assertEquals("It says why.", e.getMessage());
            assertEquals("create", assertThrows(HeavenException.class, api::create).permission());
            e = assertThrows(HeavenException.class, api::create);
            assertEquals(List.of("paused", "r"), List.of(e.state(), e.run()));
            assertEquals(61, assertThrows(HeavenException.class, api::create).retryAfterSeconds());
            e = assertThrows(HeavenException.class, api::create);
            assertEquals(List.of("no_answer", 403), List.of(e.code(), e.status()));
            assertEquals(5, fake.seen.size());
        }
    }

    @Test
    void maxRetries0SendsOnce() {
        try (var fake = new FakeHeaven(DROP)) {
            var e = assertThrows(HeavenException.class, () -> fake.client(0).sandboxes().create());
            assertEquals("The connection to Heaven failed. The change may or may not have been made. Send it again with idempotency key "
                    + e.idempotencyKey() + " to find out. It is never made twice.", e.getMessage());
            assertEquals(1, fake.seen.size());
        }
    }

    @Test
    void theKeyGoesOnlyToHeavensOwnAddress() {
        try (var fake = new FakeHeaven(json(200, Map.of()))) {
            var client = fake.client();
            for (String path : List.of("//evil.example/x", "/\\evil.example", "https://evil.example/x", "/v2/../x", "/v2/a%2fb", "/v2/x?y=1")) {
                assertThrows(IllegalArgumentException.class, () -> client.request("GET", path, null, null), path);
            }
            assertEquals(Map.of(), client.request("POST", "/v2/sandboxes", Map.of(), null));
            assertEquals(1, fake.seen.size());
            assertEquals("Bearer project-key", fake.last().header("Authorization"));
            assertNotNull(fake.last().key());
        }
    }
}
