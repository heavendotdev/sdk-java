package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A sandbox found by its name, and a command found by its reference. */
@Timeout(20)
class ReconnectTest {
    private static final Reply NONE = refusal(404, "not_found");
    private static final Reply TAKEN = refusal(409, "name_taken");

    private static SandboxOptions options() {
        return new SandboxOptions();
    }

    @Test
    void aSandboxThatIsThereStaysAsItIs() {
        for (String state : List.of("running", "queued", "paused", "stopped")) {
            try (var fake = new FakeHeaven(sandbox(state))) {
                var found = fake.client().sandboxes().getOrCreate("web", options().size("large").labels(Map.of("team", "web")));
                assertEquals(List.of(state, false), List.of(found.sandbox().state(), found.created()));
                assertEquals(List.of("GET /v2/sandboxes/web"), fake.lines());
            }
        }
    }

    @Test
    void aNewOneIsCreatedOnceAndWaitedFor() {
        try (var fake = new FakeHeaven(NONE, DROP, sandbox("queued"), sandbox("running"))) {
            var options = options().size("small").idempotencyKey("k");
            var made = fake.client().sandboxes().getOrCreate("web", options);
            assertEquals(List.of("running", true), List.of(made.sandbox().state(), made.created()));
            var posts = fake.seen.subList(1, 3);
            for (var r : posts) assertEquals(List.of("k", Map.of("name", "web", "size", "small")), List.of(r.key(), r.json()));
            // The caller's options are left alone.
            assertEquals(Map.of("size", "small"), options.all());
        }
    }

    private static boolean deleted(FakeHeaven fake) {
        synchronized (fake.seen) {
            return fake.seen.stream().anyMatch(r -> r.method().equals("DELETE"));
        }
    }

    @Test
    void aNewOneThatDoesNotStartStaysAndTheErrorHasIt() {
        // Too long.
        try (var fake = new FakeHeaven(NONE).fallback(r -> sandbox("queued"))) {
            var e = assertThrows(SandboxTimeoutException.class,
                    () -> fake.client().sandboxes().getOrCreate("web", options().timeout(Duration.ofSeconds(3))));
            assertEquals(List.of("s", "queued", "r"), List.of(e.sandbox().id(), e.sandbox().state(), e.run()));
            assertTrue(e.getMessage().contains("Sandbox s was not deleted") && e.getMessage().contains("cost money"), e.getMessage());
            assertFalse(deleted(fake));
        }
        // An error, and the same error's details.
        try (var fake = new FakeHeaven(NONE, sandbox("queued"), refusal(403, "permission_missing", "permission", "status"))) {
            var e = assertThrows(HeavenException.class, () -> fake.client().sandboxes().getOrCreate("web"));
            assertEquals(List.of("permission_missing", 403, "status", "r", "s"), List.of(e.code(), e.status(), e.permission(), e.run(), e.sandbox().id()));
            assertTrue(e.getMessage().contains("Sandbox s was not deleted"), e.getMessage());
            assertFalse(deleted(fake));
        }
        // Someone else stopped it.
        try (var fake = new FakeHeaven(NONE, sandbox("queued"), sandbox("stopped"))) {
            var e = assertThrows(SandboxFailedException.class, () -> fake.client().sandboxes().getOrCreate("web"));
            assertEquals("stopped", e.sandbox().state());
            assertFalse(deleted(fake));
        }
        // Without the wait, it comes back as it was accepted.
        try (var fake = new FakeHeaven(NONE, sandbox("queued"))) {
            var made = fake.client().sandboxes().getOrCreate("web", options().wait(false));
            assertEquals(List.of("queued", true), List.of(made.sandbox().state(), made.created()));
            assertEquals(2, fake.seen.size());
        }
        // create still leaves nothing behind.
        try (var fake = new FakeHeaven(sandbox("queued"), refusal(403, "permission_missing"), DELETED)) {
            var e = assertThrows(HeavenException.class, () -> fake.client().sandboxes().create(options().name("web")));
            assertNull(e.sandbox());
            assertTrue(deleted(fake));
        }
    }

    @Test
    void aCreatorThatIsInterruptedLeavesTheSandboxToWhoeverFoundIt() throws Exception {
        for (String held : List.of("GET /v2/runs/r", "POST /v2/sandboxes")) {
            var made = new AtomicBoolean();
            var running = new AtomicBoolean();
            var arrived = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            try (var fake = new FakeHeaven().fallback(r -> {
                if (r.method().equals("POST")) made.set(true);
                if ((r.method() + " " + r.path()).equals(held) && arrived.getCount() > 0) {
                    arrived.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return !made.get() ? NONE : sandbox(running.get() ? "running" : "queued");
            })) {
                var thrown = new AtomicReference<Throwable>();
                var flag = new AtomicBoolean();
                var creator = fake.client().sandboxes();
                var thread = new Thread(() -> {
                    try {
                        creator.getOrCreate("web");
                    } catch (Throwable e) {
                        thrown.set(e);
                    }
                    flag.set(Thread.currentThread().isInterrupted());
                });
                thread.start();
                arrived.await();
                var other = fake.client().sandboxes().getOrCreate("web");
                assertEquals(List.of("queued", false), List.of(other.sandbox().state(), other.created()));
                thread.interrupt();
                if (held.startsWith("POST")) release.countDown();
                thread.join();
                release.countDown();
                var e = assertInstanceOf(HeavenException.class, thrown.get());
                assertEquals(List.of("interrupted", "s"), List.of(e.code(), e.sandbox().id()));
                assertTrue(e.getMessage().contains("cost money"), e.getMessage());
                assertTrue(flag.get(), "the interrupt was lost");
                running.set(true);
                assertEquals("running", other.sandbox().waitFor().state());
                assertFalse(deleted(fake), String.join("\n", fake.lines()));
            }
        }
    }

    @Test
    void aNameThatSomeoneElseTookFirstIsReadOnceMore() {
        try (var fake = new FakeHeaven(NONE, TAKEN, sandbox("starting"))) {
            var found = fake.client().sandboxes().getOrCreate("web");
            assertEquals(List.of("starting", false), List.of(found.sandbox().state(), found.created()));
            assertEquals(List.of("GET /v2/sandboxes/web", "POST /v2/sandboxes", "GET /v2/sandboxes/web"), fake.lines());
        }
        // A snapshot has the name, so there is no sandbox to find.
        try (var fake = new FakeHeaven(NONE, TAKEN, NONE)) {
            assertEquals("name_taken", assertThrows(HeavenException.class, () -> fake.client().sandboxes().getOrCreate("web")).code());
            assertEquals(3, fake.seen.size());
        }
        try (var fake = new FakeHeaven(NONE, TAKEN, refusal(403, "permission_missing"))) {
            var e = assertThrows(HeavenException.class, () -> fake.client().sandboxes().getOrCreate("web"));
            assertEquals("permission_missing", e.code());
            assertEquals("name_taken", ((HeavenException) e.getSuppressed()[0]).code());
        }
        // create itself is as strict as before.
        try (var fake = new FakeHeaven(TAKEN)) {
            assertEquals("name_taken", assertThrows(HeavenException.class, () -> fake.client().sandboxes().create(options().name("web"))).code());
            assertEquals(1, fake.seen.size());
        }
    }

    @Test
    void nothingIsCreatedUnlessHeavenSaysThatThereIsNone() {
        for (var reply : List.of(refusal(403, "permission_missing"), DROP, raw(404, "<html>Not found</html>", "text/html"))) {
            try (var fake = new FakeHeaven().fallback(r -> reply)) {
                assertThrows(HeavenException.class, () -> fake.client().sandboxes().getOrCreate("web"));
                assertTrue(fake.seen.stream().allMatch(r -> r.method().equals("GET")));
            }
        }
        try (var fake = new FakeHeaven(sandbox("deleted"))) {
            var api = fake.client().sandboxes();
            assertThrows(IllegalArgumentException.class, () -> api.getOrCreate("web", options().name("other")));
            assertThrows(IllegalArgumentException.class, () -> api.getOrCreate("web", options().cwd("/work")));
            assertEquals(0, fake.seen.size());
            assertThrows(IllegalArgumentException.class, () -> api.getOrCreate("sb_1"), "an ID passed for a name");
        }
    }

    @Test
    void aReferenceFindsTheCommandAgainAndGoesOnAfterItsCursor() {
        String saved;
        try (var fake = new FakeHeaven(sandbox("running"), job("running"), job("running", "stdout", "a", "next", "1"))) {
            fake.fallback(r -> job("finished", "next", "1"));
            var references = new ArrayList<SandboxJobReference>();
            var job = fake.client().sandboxes().get("web").exec("make", options().wait(false));
            assertEquals("{\"sandbox\":\"s\",\"job\":\"j\"}", job.reference().toJson());
            job.stream(chunk -> references.add(chunk.reference(chunk.next())));
            saved = references.get(0).toJson();
            assertEquals("{\"sandbox\":\"s\",\"job\":\"j\",\"after\":\"1\"}", saved);
        }
        try (var fake = new FakeHeaven(job("running"), job("finished", "stdout", "b", "next", "2", "exit_code", 0),
                job("finished", "next", "2", "exit_code", 0))) {
            var reference = SandboxJobReference.fromJson(saved);
            var output = new StringBuilder();
            fake.client().sandboxes().attach(reference).stream(reference.after(), chunk -> output.append(chunk.stdout()));
            assertEquals("b", output.toString());
            assertEquals(List.of("GET /v2/sandboxes/s/jobs/j", "GET /v2/sandboxes/s/jobs/j/logs?wait_seconds=20",
                    "GET /v2/sandboxes/s/jobs/j/logs?wait_seconds=20"), fake.lines());
            assertEquals("1", fake.seen.get(1).one("after"));
        }
    }

    /** A key without {@code status}: it can use a command, and reads no sandbox. */
    private static Reply onlyCommands(Seen r) {
        if (!r.path().contains("/jobs/")) return refusal(403, "permission_missing", "permission", "status");
        if (r.path().endsWith("/input")) {
            boolean end = Boolean.TRUE.equals(r.json().get("end"));
            return json(200, fields("sandbox", "sb_1", "job", "j", "offset", end ? 1 : r.json().get("data").equals("") ? 0 : 1, "closed", end));
        }
        if (r.path().endsWith("/logs")) return job("finished", "sandbox", "sb_1", "stdout", "b", "stdout_bytes", 2, "stderr_bytes", 0, "next", "2", "exit_code", 0);
        return job(r.path().endsWith("/cancel") ? "cancelled" : "running", "sandbox", "sb_1", "exit_code", r.path().endsWith("/cancel") ? 143 : null);
    }

    @Test
    void aCommandCanBeHandedOverWithoutTheStatusPermission() {
        // The reference has a name, which another sandbox can get later. What follows goes to the ID that Heaven answered.
        try (var fake = new FakeHeaven().fallback(ReconnectTest::onlyCommands)) {
            var api = fake.client().sandboxes();
            var job = api.attach(new SandboxJobReference("web", "j", "1"));
            assertEquals(List.of("GET /v2/sandboxes/web/jobs/j"), fake.lines());
            assertEquals(List.of("sb_1", "j", "running"), List.of(job.sandboxId(), job.id(), job.state()));
            assertEquals("{\"sandbox\":\"sb_1\",\"job\":\"j\",\"after\":\"1\"}", job.reference("1").toJson());

            var output = new StringBuilder();
            job.stream("1", chunk -> {
                assertEquals("sb_1", chunk.sandboxId());
                output.append(chunk.stdout());
            });
            assertEquals("b", output.toString());
            assertEquals(1, job.writeStdin("a"));
            job.closeStdin();
            assertTrue(job.stdinStatus().closed());
            var late = assertThrows(SandboxTimeoutException.class, () -> job.waitFor(Duration.ofSeconds(1)));
            assertNull(late.sandbox());
            assertNull(late.run());
            assertEquals(List.of("j", "sb_1"), List.of(late.job(), late.command().sandboxId()));
            var ended = job.cancel();
            assertEquals(List.of("cancelled", "sb_1"), List.of(ended.state(), ended.sandboxId()));
            assertTrue(fake.lines().stream().skip(1).allMatch(line -> line.contains(" /v2/sandboxes/sb_1/jobs/j")), fake.lines().toString());

            // The sandbox is never made up, and never read behind the caller's back.
            int sent = fake.seen.size();
            for (var any : List.of(job, ended)) {
                var e = assertThrows(IllegalStateException.class, any::sandbox);
                assertTrue(e.getMessage().contains("get(job.sandboxId())") && e.getMessage().contains("status permission"), e.getMessage());
            }
            assertEquals(sent, fake.seen.size());
            var denied = assertThrows(HeavenException.class, () -> api.get(job.sandboxId()));
            assertEquals(List.of("permission_missing", "status"), List.of(denied.code(), denied.permission()));
        }
        // A command without an exit code, and a refusal, say which one it was.
        try (var fake = new FakeHeaven(job("unknown", "sandbox", "sb_1"), refusal(403, "permission_missing", "permission", "result"))) {
            var api = fake.client().sandboxes();
            var lost = api.attach(new SandboxJobReference("sb_1", "j"));
            var e = assertThrows(SandboxFailedException.class, lost::waitFor);
            assertNull(e.sandbox());
            assertEquals("sb_1", e.command().sandboxId());
            var denied = assertThrows(HeavenException.class, () -> api.attach(new SandboxJobReference("sb_1", "j")));
            assertEquals(List.of("permission_missing", "result", "j"), List.of(denied.code(), denied.permission(), denied.job()));
            assertEquals(2, fake.seen.size());
        }
    }

    @Test
    void aCommandOfASandboxThatWasReadKeepsThatSandbox() {
        try (var fake = new FakeHeaven(sandbox("running")).fallback(r -> job("finished", "exit_code", 0))) {
            var box = fake.client().sandboxes().get("web");
            for (var job : List.of(box.exec("true"), box.exec("true", options().wait(false)).waitFor(), box.result("j"), box.logs("j", null))) {
                assertSame(box, job.sandbox());
                assertEquals("s", job.sandboxId());
            }
        }
    }

    @Test
    void aReferenceIsReadLenientlyButNeverGuessed() {
        assertEquals(new SandboxJobReference("s", "j"), SandboxJobReference.fromJson("{\"job\":\"j\",\"sandbox\":\"s\",\"after\":null,\"later\":1}"));
        assertEquals(new SandboxJobReference("s", "j"), new SandboxJobReference("s", "j", ""));
        for (var bad : List.of("", "[]", "{}", "{\"sandbox\":\"s\"}", "{\"sandbox\":\"s/../x\",\"job\":\"j\"}", "{\"sandbox\":\"s\",\"job\":\"j\",\"after\":1}")) {
            assertThrows(IllegalArgumentException.class, () -> SandboxJobReference.fromJson(bad), bad);
        }
    }
}
