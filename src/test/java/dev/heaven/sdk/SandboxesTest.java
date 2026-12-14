package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.json;
import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SandboxesTest {
    static final FakeHeaven.Reply RUNNING = json(200, Map.of("sandbox", "s", "ticket", "t", "phase", "running"));
    static final FakeHeaven.Reply QUEUED = json(202, Map.of("sandbox", "s", "ticket", "t", "phase", "queued", "pending", true));
    static final FakeHeaven.Reply CLOSED = json(200, Map.of("sandbox", "s", "ticket", "t", "phase", "closed", "outcome", "destroyed"));

    private Sandboxes api(FakeHeaven fake) {
        return Heaven.builder().baseUrl(fake.url()).apiKey("project-test").build().sandboxes();
    }

    @Test void timeoutCancelAndReconnect() {
        try (var fake = new FakeHeaven(QUEUED, QUEUED, CLOSED, json(403, Map.of("error", "other project", "code", "forbidden")), CLOSED)) {
            var api = api(fake);
            var box = api.createDetached("demo", "small", 60, "create-1");
            assertEquals("Bearer project-test", fake.last().header("authorization"));
            assertEquals("/v1/sandbox/create", fake.last().path());
            assertEquals("create-1", fake.last().header("idempotency-key"));
            var timeout = assertThrows(HeavenException.class, () -> box.waitFor(Duration.ZERO));
            assertEquals("timeout", timeout.kind());
            assertEquals("t", timeout.operationId());
            api.ticket(box.ticket()).cancel();
            assertEquals("t", fake.seen.get(1).one("ticket"));
            assertEquals(Map.of("ticket", "t", "action", "cancel"), fake.last().json());
            assertEquals("forbidden", assertThrows(HeavenException.class, () -> api.connect("other")).kind());
            assertEquals("sandbox_failed", assertThrows(HeavenException.class, api::create).kind());
        }
    }

    @Test void commandsFilesLogsPreviewsAndCleanup() {
        try (var fake = new FakeHeaven(QUEUED, RUNNING, FakeHeaven.DROP, json(202, Map.of("job", "j", "pending", true)),
                json(200, Map.of("job", "j", "exit_code", 7, "output", "b2sK")),
                json(200, Map.of("output", "/w==", "next", 2)), json(200, Map.of("bytes", 1)),
                new FakeHeaven.Reply(200, new byte[]{-1}, Map.of(), false, false),
                json(200, Map.of("name", "demo", "revision", 1)), json(200, Map.of("withdrawn", true)), CLOSED)) {
            try (var box = api(fake).createAsync(null, null, null, Duration.ofSeconds(5)).join()) {
                var job = box.execDetached("cmd", "j");
                assertEquals("j", fake.seen.get(2).header("idempotency-key"));
                assertEquals("j", fake.seen.get(3).header("idempotency-key"));
                var result = box.result(job.job());
                assertEquals(7, result.exitCode());
                assertEquals("ok\n", result.text());
                assertArrayEquals(new byte[]{-1}, box.logs(job.job(), 1).output());
                assertEquals("1", fake.last().one("offset"));
                assertEquals(1, box.writeFile("/a b", new byte[]{-1}));
                assertArrayEquals(new byte[]{-1}, fake.last().body());
                assertArrayEquals(new byte[]{-1}, box.readFile("/a b"));
                assertEquals("/a b", fake.last().one("path"));
                box.preview(3000);
                assertEquals("private", fake.last().json().get("visibility"));
                assertTrue(box.withdraw("demo", 1));
            }
            assertEquals("/v1/sandbox/delete", fake.last().path());
        }
    }

    @Test void projectStorageAndJobRetry() {
        var storage = json(200, Map.of("storage", Map.of("quote", "price", "maximum", 20)));
        try (var fake = new FakeHeaven(json(200, Map.of("selected", "p")), RUNNING, storage, storage, storage,
                FakeHeaven.DROP, json(202, Map.of("job", "j", "pending", true)))) {
            var api = api(fake);
            assertEquals("p", api.project().get("selected"));
            var box = api.connect("s");
            box.storage("save");
            assertEquals("save", fake.last().one("save"));
            var quote = Fields.map(box.quote(90), "storage");
            assertEquals(20, quote.get("maximum"));
            assertEquals(90, fake.last().json().get("seconds"));
            box.extend(Fields.str(quote, "quote"), "extend-1");
            assertEquals("price", fake.last().json().get("quote"));
            assertEquals("extend-1", fake.last().header("idempotency-key"));
            box.execDetached("true", null);
            var job = fake.seen.get(5).json().get("job");
            assertNotNull(job);
            assertEquals(job, fake.seen.get(5).header("idempotency-key"));
            assertEquals(job, fake.seen.get(6).header("idempotency-key"));
            assertEquals(job, fake.seen.get(6).json().get("job"));
        }
    }

    @Test void interruptedWaitKeepsTicketAndInterruptStatus() {
        try (var fake = new FakeHeaven(QUEUED)) {
            var box = api(fake).createDetached("demo", null, null, "create-1");
            Thread.currentThread().interrupt();
            try {
                var error = assertThrows(HeavenException.class, () -> box.waitFor(Duration.ofMinutes(1)));
                assertEquals("t", error.operationId());
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test void pollErrorsKeepAcceptedIdsAndListExposesCreationTime() {
        var denied = json(403, Map.of("error", "cannot poll", "code", "forbidden"));
        var created = "2026-12-13T10:01:00Z";
        var entry = Map.of("sandbox", "s", "ticket", "t", "phase", "running", "created_at", created);
        try (var fake = new FakeHeaven(QUEUED, denied, RUNNING, json(202, Map.of("job", "j", "pending", true)), denied,
                json(200, Map.of("job", "j", "exit_code", 7)), json(200, Map.of("sandboxes", java.util.List.of(entry))))) {
            var api = api(fake);
            var start = assertThrows(HeavenException.class, api::create);
            assertEquals("forbidden", start.kind());
            assertEquals(403, start.status());
            assertTrue(start.fromHeaven());
            assertEquals("t", start.operationId());
            var box = api.ticket(start.operationId());
            assertNull(box.createdAt());
            var command = assertThrows(HeavenException.class, () -> box.exec("cmd"));
            assertEquals("j", command.operationId());
            assertEquals(7, box.result(command.operationId()).exitCode());
            assertEquals(created, api.list().get(0).createdAt());
            assertEquals(2, fake.seen.stream().filter(r -> r.method().equals("POST")).count());
        }
    }
}
