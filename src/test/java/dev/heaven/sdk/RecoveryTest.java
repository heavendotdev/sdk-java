package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** Waits that outlast a lost connection or a release of Heaven's, and what happens when they cannot. */
class RecoveryTest {
    private static SandboxOptions options() {
        return new SandboxOptions();
    }

    /** Heaven answers 503 without a body until {@code until} seconds, as a proxy does during a restart. */
    private static Reply away(FakeHeaven fake, double until, Reply then) {
        return fake.now < until ? raw(503, "<html>restarting</html>", "text/html") : then;
    }

    private static long changes(FakeHeaven fake) {
        synchronized (fake.seen) {
            return fake.seen.stream().filter(r -> !r.method().equals("GET")).count();
        }
    }

    @Test
    void aCreateOutlastsEightSecondsOfErrorsWithoutASecondCreateOrADelete() {
        try (var fake = new FakeHeaven(sandbox("queued"))) {
            fake.fallback(r -> away(fake, 8, sandbox("running")));
            var box = fake.client().sandboxes().create();
            assertEquals("running", box.state());
            assertTrue(fake.now >= 8, "it never saw the end of the outage");
            assertEquals(1, changes(fake), String.join("\n", fake.lines()));
            assertEquals(List.of("GET /v2/runs/r?wait_seconds=20"), fake.lines().stream().skip(1).distinct().toList());
        }
    }

    private record Start(String action, Function<Sandbox, Sandbox> send) {}

    @Test
    void startResumeAndForkOutlastTheSameOutage() {
        for (var s : List.of(new Start("start", Sandbox::start), new Start("resume", Sandbox::resume),
                new Start("fork", Sandbox::fork), new Start("stop", Sandbox::stop))) {
            String goal = s.action.equals("stop") ? "stopped" : "running";
            try (var fake = new FakeHeaven(sandbox("stopped"), sandbox(s.action.equals("stop") ? "stopping" : "queued"))) {
                fake.fallback(r -> away(fake, 8, sandbox(goal)));
                var box = s.send.apply(fake.client().sandboxes().get("s"));
                assertEquals(goal, box.state(), s.action);
                assertEquals(1, changes(fake), s.action + ": " + fake.lines());
            }
        }
    }

    @Test
    void aCommandAndItsOutputOutlastTheOutage() {
        try (var fake = new FakeHeaven(sandbox("running"), job("running"))) {
            fake.fallback(r -> away(fake, 8, job("finished", "exit_code", 0, "stdout", "done")));
            var result = fake.client().sandboxes().get("s").exec("make");
            assertEquals(List.of(0, "done"), List.of(result.exitCode(), result.stdout()));
            assertEquals(1, changes(fake));
        }
        try (var fake = new FakeHeaven(sandbox("running"), job("running"))) {
            fake.fallback(r -> away(fake, 8, job("finished", "exit_code", 0, "stdout", "done", "next", "4.0", "stdout_bytes", 4, "stderr_bytes", 0)));
            var seen = new ArrayList<String>();
            fake.client().sandboxes().get("s").exec("make", options().wait(false)).stream(chunk -> seen.add(chunk.stdout()));
            assertEquals(List.of("done"), seen);
        }
    }

    @Test
    void aWaitThatEndsDuringTheOutageDeletesTheSandboxOrSaysWhichOneIsLeft() {
        // The caller's time is up while Heaven is away. Its delete then reaches Heaven.
        try (var fake = new FakeHeaven(sandbox("queued"))) {
            fake.fallback(r -> r.method().equals("DELETE") ? DELETED : away(fake, 1000, sandbox("running")));
            var e = assertThrows(SandboxTimeoutException.class, () -> fake.client().sandboxes().create(options().timeout(Duration.ofSeconds(3))));
            assertTrue(e.getMessage().contains("so it was deleted"), e.getMessage());
            // A request may take what is left of the wait, in real time. When that is only
            // milliseconds, a busy computer ends the wait there instead of at 3 seconds.
            assertTrue(fake.now > 2 && fake.now < 3.001, "gave up after " + fake.now);
            assertEquals("DELETE /v2/sandboxes/s", fake.last().line());
        }
        // Heaven is away for the delete as well, so the error names what may still run.
        try (var fake = new FakeHeaven(sandbox("queued"))) {
            fake.fallback(r -> away(fake, 1000, sandbox("running")));
            var e = assertThrows(HeavenException.class, () -> fake.client().sandboxes().create(options().timeout(Duration.ofSeconds(3))));
            assertEquals(List.of("cleanup_failed", "r"), List.of(e.code(), e.run()));
            assertTrue(e.getMessage().startsWith("Sandbox s did not start, and deleting it failed"), e.getMessage());
            assertEquals(1, fake.seen.stream().filter(r -> r.method().equals("POST")).count());
        }
    }

    @Test
    void aWaitGivesUpFiveMinutesAfterTheLastAnswer() {
        try (var fake = new FakeHeaven(sandbox("queued"))) {
            fake.fallback(r -> r.method().equals("DELETE") ? DELETED : away(fake, 1e9, null));
            var e = assertThrows(HeavenException.class, () -> fake.client().sandboxes().create(options().timeout(Duration.ofHours(1))));
            assertEquals(List.of("no_answer", "r"), List.of(e.code(), e.run()));
            assertTrue(fake.now >= 300 && fake.now < 320, "gave up after " + fake.now);
            assertEquals("DELETE /v2/sandboxes/s", fake.last().line());
        }
        // A command keeps running. The error names it.
        try (var fake = new FakeHeaven(sandbox("running"), job("running"))) {
            fake.fallback(r -> away(fake, 1e9, null));
            var e = assertThrows(HeavenException.class, () -> fake.client().sandboxes().get("s").exec("make"));
            assertEquals(List.of("no_answer", "j"), List.of(e.code(), e.job()));
            assertTrue(fake.seen.stream().noneMatch(r -> r.method().equals("DELETE") || r.path().endsWith("/cancel")));
        }
        // Without a wait that has begun, a read is sent only as often as maxRetries says.
        try (var fake = new FakeHeaven()) {
            fake.fallback(r -> away(fake, 1e9, null));
            assertEquals("no_answer", assertThrows(HeavenException.class, () -> fake.client().sandboxes().get("s")).code());
            assertEquals(6, fake.seen.size());
        }
    }

    @Test
    void anInterruptDuringTheOutageEndsTheWaitAndDeletesTheNewSandbox() throws Exception {
        try (var fake = new FakeHeaven(sandbox("queued"))) {
            var held = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            fake.fallback(r -> {
                if (r.method().equals("DELETE")) return DELETED;
                if (fake.now > 4 && held.getCount() > 0) {
                    held.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return away(fake, 1e9, null);
            });
            var thrown = new AtomicReference<Throwable>();
            var flag = new AtomicReference<Boolean>();
            var api = fake.client().sandboxes();
            var thread = new Thread(() -> {
                try {
                    api.create();
                } catch (Throwable e) {
                    thrown.set(e);
                }
                flag.set(Thread.currentThread().isInterrupted());
            });
            thread.start();
            held.await();
            thread.interrupt();
            thread.join();
            release.countDown();
            assertEquals("interrupted", assertInstanceOf(HeavenException.class, thrown.get()).code());
            assertTrue(flag.get(), "the interrupt was lost");
            assertEquals("DELETE /v2/sandboxes/s", fake.last().line());
        }
    }

    @Test
    void detachedWorkIsLeftAloneAndCanBeWaitedForLater() {
        try (var fake = new FakeHeaven(sandbox("queued"))) {
            fake.fallback(r -> away(fake, 8, sandbox("running")));
            var api = fake.client().sandboxes();
            var accepted = api.create(options().wait(false));
            assertEquals(List.of("queued", 1), List.of(accepted.state(), fake.seen.size()));
            assertEquals("running", accepted.waitFor().state());
            assertEquals(1, changes(fake));
        }
    }

    /** Pages that a proxy answers of its own, with no answer from Heaven in them. */
    private static final List<Reply> PAGES = List.of(raw(500, "<html>Internal Server Error</html>", "text/html"),
            raw(520, "<html>Web server is returning an unknown error</html>", "text/html"), raw(521, "error code: 521", "text/plain"),
            raw(522, "", "text/html"), raw(524, "<html>A timeout occurred</html>", "text/html"), raw(530, "<html>Error 1016</html>", "text/html"));

    @Test
    void proxyPagesDuringAStatusCheckKeepTheSandbox() {
        for (var s : List.of(new Start("create", null), new Start("start", Sandbox::start), new Start("resume", Sandbox::resume),
                new Start("fork", Sandbox::fork))) {
            var pages = new ArrayDeque<>(PAGES);
            try (var fake = s.send == null ? new FakeHeaven(sandbox("queued")) : new FakeHeaven(sandbox("stopped"), sandbox("queued"))) {
                fake.fallback(r -> {
                    synchronized (pages) {
                        var page = pages.poll();
                        return page != null ? page : sandbox("running");
                    }
                });
                var api = fake.client().sandboxes();
                var box = s.send == null ? api.create() : s.send.apply(api.get("s"));
                assertEquals("running", box.state(), s.action);
                assertEquals(1, changes(fake), s.action + ": " + fake.lines());
                assertTrue(pages.isEmpty(), s.action + " stopped reading early");
            }
        }
    }

    @Test
    void anExplicitRefusalDuringAStatusCheckEndsTheWait() {
        // Heaven itself answered, so the wait ends. A new sandbox is deleted.
        try (var fake = new FakeHeaven(sandbox("queued"), refusal(500, "internal")).fallback(r -> DELETED)) {
            var e = assertThrows(HeavenException.class, () -> fake.client().sandboxes().create());
            assertEquals(List.of("internal", 500, "r"), List.of(e.code(), e.status(), e.run()));
            assertEquals(List.of("POST /v2/sandboxes", "GET /v2/runs/r?wait_seconds=20", "DELETE /v2/sandboxes/s"), fake.lines());
        }
        // A saved sandbox is left as it is.
        try (var fake = new FakeHeaven(sandbox("stopped"), sandbox("queued"), refusal(500, "internal"))) {
            var box = fake.client().sandboxes().get("s");
            assertEquals("internal", assertThrows(HeavenException.class, box::start).code());
            assertEquals(3, fake.seen.size());
        }
        // A proxy page that is not a server error is no reason to wait either.
        try (var fake = new FakeHeaven(sandbox("queued"), raw(404, "<html>Not found</html>", "text/html")).fallback(r -> DELETED)) {
            assertEquals("no_answer", assertThrows(HeavenException.class, () -> fake.client().sandboxes().create()).code());
            assertEquals("DELETE /v2/sandboxes/s", fake.last().line());
        }
    }

    @Test
    void aChangeThatAProxyAnsweredIsSentAgainWithTheSameKey() {
        try (var fake = new FakeHeaven(raw(520, "<html>unknown error</html>", "text/html"), raw(500, "", "text/html"), sandbox("queued"),
                sandbox("running"))) {
            var box = fake.client().sandboxes().create();
            assertEquals("running", box.state());
            var posts = fake.seen.stream().filter(r -> r.method().equals("POST")).toList();
            assertEquals(3, posts.size());
            assertEquals(1, posts.stream().map(Seen::key).distinct().count(), "a new key was made");
            assertTrue(fake.seen.stream().noneMatch(r -> r.method().equals("DELETE")));
        }
    }

    @Test
    void proxyPagesUntilTheCallersTimeEndAreATimeoutAndDetachedWorkReadsNothing() {
        try (var fake = new FakeHeaven(sandbox("queued"))) {
            fake.fallback(r -> r.method().equals("DELETE") ? DELETED : raw(521, "error code: 521", "text/plain"));
            var e = assertThrows(SandboxTimeoutException.class, () -> fake.client().sandboxes().create(options().timeout(Duration.ofSeconds(3))));
            assertTrue(e.getMessage().contains("so it was deleted"), e.getMessage());
            assertEquals("DELETE /v2/sandboxes/s", fake.last().line());
        }
        try (var fake = new FakeHeaven(sandbox("queued")).fallback(r -> raw(521, "error code: 521", "text/plain"))) {
            assertEquals("queued", fake.client().sandboxes().create(options().wait(false)).state());
            assertEquals(1, fake.seen.size());
        }
    }

    @Test
    void aRepeatedRequestAfterALostAnswerFindsTheSameSandbox() {
        try (var fake = new FakeHeaven(DROP, sandbox("queued"), sandbox("running"), sandbox("running"))) {
            var api = fake.client().sandboxes();
            var key = Heaven.newIdempotencyKey();
            var box = api.create(options().idempotencyKey(key));
            var again = api.create(options().idempotencyKey(key));
            assertEquals(List.of("s", "s", "running"), List.of(box.id(), again.id(), again.state()));
            var posts = fake.seen.stream().filter(r -> r.method().equals("POST")).toList();
            assertEquals(3, posts.size());
            assertTrue(posts.stream().allMatch(r -> key.equals(r.key())));
            assertTrue(fake.seen.stream().noneMatch(r -> r.method().equals("DELETE")));
        }
    }
}
