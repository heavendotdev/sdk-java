package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.json;
import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SandboxesTest {
    static final FakeHeaven.Reply RUNNING = json(200, Map.of("sandbox", "s", "ticket", "t", "phase", "running"));
    static final FakeHeaven.Reply QUEUED = json(202, Map.of("sandbox", "s", "ticket", "t", "phase", "queued", "pending", true));
    static final FakeHeaven.Reply CLOSED = json(200, Map.of("sandbox", "s", "ticket", "t", "phase", "closed", "outcome", "destroyed"));

    private Sandboxes api(FakeHeaven fake) {
        return Heaven.builder().baseUrl(fake.url()).apiKey("project-test").build().sandboxes();
    }

    /** A status for sandbox s. A 202 is pending. Extra fields come in name, value pairs. */
    static FakeHeaven.Reply state(int code, String ticket, String phase, String... extra) {
        Map<String, Object> m = new LinkedHashMap<>(Map.of("sandbox", "s", "ticket", ticket, "phase", phase));
        for (int i = 0; i < extra.length; i += 2) m.put(extra[i], extra[i + 1]);
        if (code == 202) m.put("pending", true);
        return json(code, m);
    }

    static String line(FakeHeaven.Seen s) {
        return s.method() + " " + s.path();
    }

    @Test void timeoutCancelAndReconnect() {
        try (var fake = new FakeHeaven(QUEUED, QUEUED, CLOSED, json(403, Map.of("error", "other project", "code", "forbidden")), CLOSED)) {
            var api = api(fake);
            var box = api.createDetached("demo", "small", 60, "create-1", true, "a".repeat(64), "b".repeat(64));
            var create = fake.last();
            assertEquals("Bearer project-test", create.header("authorization"));
            assertEquals("POST /v1/sandboxes", line(create));
            assertEquals(Map.of("name", "demo", "size", "small", "seconds", 60,
                    "nested", true, "template", "a".repeat(64), "template_digest", "b".repeat(64)), create.json());
            assertEquals("create-1", create.header("idempotency-key"));
            var timeout = assertThrows(HeavenException.class, () -> box.waitFor(Duration.ZERO));
            assertEquals("timeout", timeout.kind());
            assertEquals("t", timeout.operationId());
            api.ticket(box.ticket()).cancel();
            assertEquals("GET /v1/sandbox-tickets/t", line(fake.seen.get(1)));
            var cancel = fake.last();
            assertEquals("POST /v1/sandbox-tickets/t/cancel", line(cancel));
            assertEquals(Map.of(), cancel.json());
            assertNotNull(cancel.header("idempotency-key"));
            assertEquals("forbidden", assertThrows(HeavenException.class, () -> api.connect("other")).kind());
            assertEquals("GET /v1/sandboxes/other", line(fake.last()));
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
                for (var exec : List.of(fake.seen.get(2), fake.seen.get(3))) {
                    assertEquals("POST /v1/sandboxes/s/exec", line(exec));
                    assertEquals("j", exec.header("idempotency-key"));
                    assertEquals(Map.of("command", "cmd", "job", "j"), exec.json());
                }
                var result = box.result(job.job());
                assertEquals("GET /v1/sandboxes/s/jobs/j", line(fake.last()));
                assertEquals(7, result.exitCode());
                assertEquals("ok\n", result.text());
                assertArrayEquals(new byte[]{-1}, box.logs(job.job(), 1).output());
                assertEquals("GET /v1/sandboxes/s/jobs/j/logs", line(fake.last()));
                assertEquals("1", fake.last().one("offset"));
                assertEquals(1, box.writeFile("/a b", new byte[]{-1}));
                assertEquals("POST /v1/sandboxes/s/files", line(fake.last()));
                assertEquals("application/octet-stream", fake.last().header("content-type"));
                assertNotNull(fake.last().header("idempotency-key"));
                assertArrayEquals(new byte[]{-1}, fake.last().body());
                assertArrayEquals(new byte[]{-1}, box.readFile("/a b"));
                assertEquals("GET /v1/sandboxes/s/files", line(fake.last()));
                assertEquals("/a b", fake.last().one("path"));
                box.preview(3000);
                assertEquals("POST /v1/sandboxes/s/previews", line(fake.last()));
                assertEquals(Map.of("port", 3000, "visibility", "private"), fake.last().json());
                assertTrue(box.withdraw("demo", 1));
                assertEquals("POST /v1/sandboxes/s/previews/withdraw", line(fake.last()));
                assertEquals(Map.of("name", "demo", "revision", 1), fake.last().json());
            }
            var delete = fake.last();
            assertEquals("DELETE /v1/sandboxes/s", line(delete));
            assertEquals(0, delete.body().length);
            assertNull(delete.header("content-type"));
            assertNotNull(delete.header("idempotency-key"));
        }
    }

    @Test void projectStorageAndJobRetry() {
        var storage = json(200, Map.of("storage", Map.of("quote", "price", "maximum", 20)));
        try (var fake = new FakeHeaven(json(200, Map.of("selected", "p")), json(200, Map.of("available", 5)), RUNNING,
                storage, storage, storage, FakeHeaven.DROP, json(202, Map.of("job", "j", "pending", true)))) {
            var api = api(fake);
            assertEquals("p", api.project().get("selected"));
            assertEquals("GET /v1/project/", line(fake.last()));
            assertEquals(5, api.wallet().get("available"));
            assertEquals("GET /v1/project/wallet", line(fake.last()));
            var box = api.connect("s");
            box.storage("a b&c");
            assertEquals("GET /v1/sandboxes/s/storage", line(fake.last()));
            assertEquals("a b&c", fake.last().one("save"));
            var quote = Fields.map(box.quote(90), "storage");
            assertEquals("POST /v1/sandboxes/s/storage/quote", line(fake.last()));
            assertEquals(20, quote.get("maximum"));
            assertEquals(Map.of("seconds", 90), fake.last().json());
            box.extend(Fields.str(quote, "quote"), "extend-1");
            assertEquals("POST /v1/sandboxes/s/storage/extend", line(fake.last()));
            assertEquals(Map.of("quote", "price"), fake.last().json());
            assertEquals("extend-1", fake.last().header("idempotency-key"));
            box.execDetached("true", null);
            var job = fake.seen.get(6).json().get("job");
            assertNotNull(job);
            assertEquals(job, fake.seen.get(6).header("idempotency-key"));
            assertEquals(line(fake.seen.get(6)), line(fake.seen.get(7)));
            assertEquals(job, fake.seen.get(7).header("idempotency-key"));
            assertEquals(job, fake.seen.get(7).json().get("job"));
        }
    }

    @Test void namedDiskSnapshot() {
        var ready = json(200, Map.of("snapshots", List.of(Map.of("snapshot", "base", "phase", "ready"))));
        var removed = json(200, Map.of("snapshots", List.of(Map.of("snapshot", "base", "phase", "deleted"))));
        try (var fake = new FakeHeaven(state(200, "t", "suspended"), ready, ready, RUNNING, removed)) {
            var api = api(fake);
            assertEquals("base", api.connect("s").snapshot("base", "save").get("snapshot"));
            assertEquals("ready", api.snapshots().get(0).get("phase"));
            api.createFromSnapshot("base");
            assertEquals("deleted", api.deleteSnapshot("base", "remove").get("phase"));
            assertEquals(Map.of("snapshot", "base", "source_ticket", "t"), fake.seen.get(1).json());
            assertEquals(Map.of("snapshot", "base"), fake.seen.get(3).json());
            assertEquals("DELETE /v1/snapshots/base", line(fake.seen.get(4)));
        }
    }

    @Test void forkUsesTheStoppedTicketAndReturnsTheChild() {
        try (var fake = new FakeHeaven(state(200, "t", "suspended", "persistence", "files"),
                json(200, Map.of("sandbox", "copy", "ticket", "u", "phase", "running")))) {
            var source = api(fake).connect("s");
            var child = source.forkDetached("child", null, "op");
            assertEquals("s", source.id());
            assertEquals("copy", child.id());
            var request = fake.seen.get(1);
            assertEquals("POST /v1/sandboxes/s/fork", line(request));
            assertEquals(Map.of("name", "child", "source_ticket", "t"), request.json());
        }
    }

    @Test void lifecycleRoutesSendOnlyTheirFieldsAndDetachedModesDoNotPoll() {
        try (var fake = new FakeHeaven(RUNNING, state(202, "t1", "stopping"), state(202, "t2", "suspending"),
                state(202, "t3", "starting"), state(202, "t4", "resuming"), state(202, "t5", "deleting"),
                state(202, "t5", "deleting"))) {
            var box = api(fake).connect("s");
            assertEquals("t1", box.stopDetached("stop-1").ticket());
            assertEquals("t2", box.suspendDetached(null).ticket());
            assertEquals("t3", box.startDetached("small", 120, "start-1").ticket());
            assertEquals("t4", box.resumeDetached(null, null, null).ticket());
            assertTrue(box.deleteDetached("delete-1").pending());
            assertEquals("t5", box.destroyDetached("delete-1").ticket());
            assertEquals(7, fake.seen.size());
            var want = List.of(
                    List.of("POST /v1/sandboxes/s/stop", Map.of(), "stop-1"),
                    List.of("POST /v1/sandboxes/s/suspend", Map.of(), ""),
                    List.of("POST /v1/sandboxes/s/start", Map.of("size", "small", "seconds", 120), "start-1"),
                    List.of("POST /v1/sandboxes/s/resume", Map.of(), ""));
            for (int i = 0; i < want.size(); i++) {
                var seen = fake.seen.get(i + 1);
                assertEquals(want.get(i).get(0), line(seen));
                assertEquals(want.get(i).get(1), seen.json());
                assertNotNull(seen.header("idempotency-key"));
                if (!want.get(i).get(2).equals("")) assertEquals(want.get(i).get(2), seen.header("idempotency-key"));
            }
            for (var delete : List.of(fake.seen.get(5), fake.seen.get(6))) {
                assertEquals("DELETE /v1/sandboxes/s", line(delete));
                assertEquals(0, delete.body().length);
                assertEquals("delete-1", delete.header("idempotency-key"));
            }
        }
    }

    @Test void stopAndSuspendRequireTheirOwnPersistence() {
        try (var fake = new FakeHeaven(RUNNING,
                state(202, "t1", "stopping"), state(200, "t1", "closed", "outcome", "suspended", "persistence", "files"),
                state(202, "t2", "suspending"), state(200, "t2", "closed", "outcome", "suspended", "persistence", "files"),
                state(200, "t3", "closed", "outcome", "suspended"),
                state(202, "t4", "stopping"), state(200, "t4", "closed", "outcome", "suspended", "persistence", "memory"),
                state(200, "t2", "closed", "outcome", "suspended", "persistence", "files"),
                state(202, "t5", "suspending"), state(200, "t5", "closed", "outcome", "suspended", "persistence", "memory"),
                state(200, "t5", "suspended", "persistence", "memory"))) {
            var api = api(fake);
            var box = api.connect("s");
            var stopped = box.stop();
            assertEquals("files", stopped.persistence());
            assertEquals("GET /v1/sandbox-tickets/t1", line(fake.seen.get(2)));

            var mismatch = assertThrows(HeavenException.class, box::suspend);
            assertEquals("sandbox_failed", mismatch.kind());
            assertEquals("t2", mismatch.operationId());
            assertTrue(mismatch.getMessage().contains("t2") && mismatch.getMessage().contains("memory"));
            assertEquals("files", mismatch.error().raw().get("persistence"));

            var missing = assertThrows(HeavenException.class, box::suspend);
            assertEquals("sandbox_failed", missing.kind());
            assertEquals("t3", missing.operationId());
            assertFalse(missing.error().raw().containsKey("persistence"));

            var memoryForStop = assertThrows(HeavenException.class, box::stop);
            assertEquals("t4", memoryForStop.operationId());
            assertEquals("memory", memoryForStop.error().raw().get("persistence"));

            var reconnected = api.ticket(mismatch.operationId());
            assertEquals("GET /v1/sandbox-tickets/t2", line(fake.last()));
            assertEquals("files", reconnected.persistence());

            assertEquals("memory", box.suspend().persistence());
            var saved = api.connect("s");
            assertEquals("suspended", saved.phase());
            assertEquals("memory", saved.persistence());

            var changes = fake.seen.stream().filter(s -> !s.method().equals("GET")).map(SandboxesTest::line).toList();
            assertEquals(List.of("POST /v1/sandboxes/s/stop", "POST /v1/sandboxes/s/suspend", "POST /v1/sandboxes/s/suspend",
                    "POST /v1/sandboxes/s/stop", "POST /v1/sandboxes/s/suspend"), changes);
        }
    }

    @Test void cancelledResumeEndsTheWaitWithoutAnotherChange() {
        try (var fake = new FakeHeaven(state(200, "t0", "suspended", "persistence", "memory"),
                state(202, "t7", "resuming"), state(200, "t7", "closed", "outcome", "cancelled"),
                state(200, "t7", "closed", "outcome", "cancelled"))) {
            var api = api(fake);
            var resuming = api.connect("s").resumeDetached("small", 300, "resume-1");
            assertEquals(Map.of("size", "small", "seconds", 300), fake.last().json());
            assertEquals("resume-1", fake.last().header("idempotency-key"));
            assertEquals("closed", resuming.cancel().phase());
            assertEquals("POST /v1/sandbox-tickets/t7/cancel", line(fake.last()));
            assertEquals(Map.of(), fake.last().json());
            var error = assertThrows(HeavenException.class, () -> resuming.waitFor(Duration.ofMinutes(1)));
            assertEquals("sandbox_failed", error.kind());
            assertEquals("t7", error.operationId());
            assertEquals("GET /v1/sandbox-tickets/t7", line(fake.last()));
            assertEquals(2, fake.seen.stream().filter(s -> s.method().equals("POST")).count());
        }
    }

    @Test void deleteRetriesTheSameRequestAndDestroyDelegates() {
        try (var fake = new FakeHeaven(RUNNING, FakeHeaven.DROP, state(202, "t8", "deleting"),
                state(200, "t8", "closed", "outcome", "destroyed"))) {
            var done = api(fake).connect("s").destroy();
            assertEquals("destroyed", done.status().get("outcome"));
            var first = fake.seen.get(1);
            var retry = fake.seen.get(2);
            for (var delete : List.of(first, retry)) {
                assertEquals("DELETE /v1/sandboxes/s", line(delete));
                assertEquals(0, delete.body().length);
            }
            assertNotNull(first.header("idempotency-key"));
            assertEquals(first.header("idempotency-key"), retry.header("idempotency-key"));
            assertEquals("GET /v1/sandbox-tickets/t8", line(fake.last()));
            assertEquals(4, fake.seen.size());
        }
    }

    @Test void pathSegmentsAreCheckedBeforeSending() {
        var hostile = json(200, Map.of("sandboxes", List.of(Map.of("sandbox", "../x", "ticket", "a/b", "phase", "running"))));
        try (var fake = new FakeHeaven(hostile, RUNNING)) {
            var api = api(fake);
            for (String bad : new String[]{null, "", "../etc", "a/b", "https://evil.test/x", "a b", "a%2Fb", "ü", "x".repeat(65)}) {
                assertThrows(IllegalArgumentException.class, () -> api.connect(bad), String.valueOf(bad));
                assertThrows(IllegalArgumentException.class, () -> api.ticket(bad), String.valueOf(bad));
            }
            assertEquals(0, fake.seen.size());
            var listed = api.list().get(0);
            assertThrows(IllegalArgumentException.class, () -> listed.stopDetached(null));
            assertThrows(IllegalArgumentException.class, () -> listed.deleteDetached(null));
            assertThrows(IllegalArgumentException.class, () -> listed.readFile("/x"));
            assertThrows(IllegalArgumentException.class, listed::cancel);
            assertEquals(1, fake.seen.size());
            var box = api.connect("a".repeat(64));
            assertEquals("GET /v1/sandboxes/" + "a".repeat(64), line(fake.last()));
            assertThrows(IllegalArgumentException.class, () -> box.result("../j"));
            assertThrows(IllegalArgumentException.class, () -> box.logs("j/k", 0));
            assertThrows(IllegalArgumentException.class, () -> box.execDetached("true", "not a job"));
            assertEquals(2, fake.seen.size());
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
                json(200, Map.of("job", "j", "exit_code", 7)), json(200, Map.of("sandboxes", List.of(entry))))) {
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
            assertEquals("GET /v1/sandboxes/s/jobs/j", line(fake.seen.get(4)));
            assertEquals(7, box.result(command.operationId()).exitCode());
            assertEquals(created, api.list().get(0).createdAt());
            assertEquals("GET /v1/sandboxes", line(fake.last()));
            assertEquals(2, fake.seen.stream().filter(r -> r.method().equals("POST")).count());
        }
    }
}
