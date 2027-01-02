package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class SandboxesTest {
    private static final Reply LOST = refusal(403, "permission_missing");

    private static SandboxOptions options() {
        return new SandboxOptions();
    }

    /** The same answer to each kind of request. */
    private static Function<Seen, Reply> answers(Reply post, Reply get, Reply delete) {
        return r -> switch (r.method()) {
            case "GET" -> get;
            case "DELETE" -> delete;
            default -> post;
        };
    }

    @Test
    void snapshotsReadsEveryPage() {
        Map<String, Object> a = Map.of("snapshot", "a", "state", "ready"), b = Map.of("snapshot", "b", "state", "ready");
        var end = new java.util.HashMap<String, Object>(Map.of("snapshots", List.of(b)));
        end.put("next_cursor", null);
        // A Heaven from before pages has no next_cursor.
        for (var last : List.of(json(200, end), json(200, Map.of("snapshots", List.of(b))))) {
            try (var fake = new FakeHeaven(json(200, Map.of("snapshots", List.of(a), "next_cursor", "more")), last)) {
                assertEquals(List.of(a, b), fake.client().sandboxes().snapshots());
                assertEquals(List.of(Map.of(), Map.of("cursor", List.of("more"))), fake.seen.stream().map(Seen::query).toList());
            }
        }
    }

    @Test
    void createSendsWhatWasSetAndWaitsForItsOwnRun() {
        try (var fake = new FakeHeaven(sandbox("queued", "run", "r1"), sandbox("starting", "run", "r1"), sandbox("running", "run", "r1"))) {
            var box = fake.client().sandboxes().create(options().name("web").size("small").stopAfterSeconds(60).idleTimeoutSeconds(0)
                    .labels(Map.of("team", "web")).budgetMicros(5).outbound("off").idempotencyKey("k"));
            assertEquals(List.of("running", "2026-12-21T17:20:04Z"), List.of(box.state(), box.createdAt()));
            assertEquals(Map.of("name", "web", "size", "small", "stop_after_seconds", 60, "idle_timeout_seconds", 0,
                    "labels", Map.of("team", "web"), "budget_micros", 5, "outbound", "off"), fake.seen.get(0).json());
            assertEquals("k", fake.seen.get(0).key());
            assertEquals(List.of("POST /v2/sandboxes", "GET /v2/runs/r1?wait_seconds=20", "GET /v2/runs/r1?wait_seconds=20"), fake.lines());
            assertEquals(List.of(0.0, 0.0, 0.25), fake.seen.stream().map(Seen::at).toList());
        }
    }

    @Test
    void updateSendsOnlyWhatChanges() {
        try (var fake = new FakeHeaven(sandbox("running"), sandbox("running", "idle_timeout_seconds", 0))) {
            var box = fake.client().sandboxes().get("s").update(options().idleTimeoutSeconds(0).idempotencyKey("k"));
            assertEquals(0, ((Number) box.status().get("idle_timeout_seconds")).intValue());
            assertEquals(List.of("PATCH /v2/sandboxes/s", "k", Map.of("idle_timeout_seconds", 0)),
                    List.of(fake.last().line(), fake.last().key(), fake.last().json()));
        }
    }

    @Test
    void aSandboxThatDoesNotStartIsDeleted() {
        var queued = sandbox("queued");
        try (var fake = new FakeHeaven().fallback(answers(queued, queued, DELETED))) {
            var e = assertThrows(SandboxTimeoutException.class, () -> fake.client().sandboxes().create(options().timeout(Duration.ofSeconds(3))));
            assertTrue(e.getMessage().contains("so it was deleted"), e.getMessage());
            assertEquals("DELETE /v2/sandboxes/s", fake.last().line());
        }
        try (var fake = new FakeHeaven().fallback(answers(queued, LOST, DELETED))) {
            var e = assertThrows(HeavenException.class, () -> fake.client().sandboxes().create());
            assertEquals(List.of("permission_missing", "r"), List.of(e.code(), e.run()));
            assertEquals("DELETE /v2/sandboxes/s", fake.last().line());
        }
        try (var fake = new FakeHeaven().fallback(answers(queued, queued, LOST))) {
            var e = assertThrows(HeavenException.class, () -> fake.client().sandboxes().create(options().timeout(Duration.ofSeconds(1))));
            assertEquals(List.of("cleanup_failed", "r"), List.of(e.code(), e.run()));
            assertTrue(e.getMessage().startsWith("Sandbox s did not start, and deleting it failed"), e.getMessage());
        }
    }

    /** Interrupt {@code work} while Heaven holds the first request that uses {@code method}. */
    private static HeavenException interrupt(FakeHeaven fake, Function<Seen, Reply> then, String method, Executable work) throws Exception {
        var arrived = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        fake.fallback(r -> {
            if (r.method().equals(method) && arrived.getCount() > 0) {
                arrived.countDown();
                try {
                    interrupted.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            return then.apply(r);
        });
        var thrown = new AtomicReference<Throwable>();
        var flag = new AtomicReference<Boolean>();
        var thread = new Thread(() -> {
            try {
                work.execute();
            } catch (Throwable e) {
                thrown.set(e);
            }
            flag.set(Thread.currentThread().isInterrupted());
        });
        thread.start();
        arrived.await();
        thread.interrupt();
        if (method.equals("POST")) interrupted.countDown();
        thread.join();
        interrupted.countDown();
        assertTrue(flag.get(), "the interrupt was lost");
        return assertInstanceOf(HeavenException.class, thrown.get());
    }

    @Test
    void anInterruptedThreadLeavesNoSandboxBehind() throws Exception {
        var queued = answers(sandbox("queued"), sandbox("queued"), DELETED);
        for (String method : List.of("POST", "GET")) {
            try (var fake = new FakeHeaven()) {
                var e = interrupt(fake, queued, method, () -> fake.client().sandboxes().create());
                assertEquals("interrupted", e.code());
                assertEquals("DELETE /v2/sandboxes/s", fake.last().line(), method);
            }
        }
        try (var fake = new FakeHeaven(sandbox("running"))) {
            var api = fake.client().sandboxes();
            var e = interrupt(fake, answers(job("running"), job("running"), DELETED), "GET", () -> {
                try (var box = api.create()) {
                    box.exec("sleep 9");
                }
            });
            assertEquals(List.of("interrupted", "j"), List.of(e.code(), e.job()));
            assertEquals("DELETE /v2/sandboxes/s", fake.last().line());
        }
    }

    @Test
    void createDeletesNothingThatCanHoldWorkOrIsAlreadyGone() {
        // A repeated request answers what became of the first one.
        try (var fake = new FakeHeaven(sandbox("stopped", "reason", Map.of("code", "idle", "message", "Nothing used it.")))) {
            var e = assertThrows(SandboxFailedException.class, () -> fake.client().sandboxes().create(options().idempotencyKey("k")));
            assertEquals("Sandbox s is stopped, not running. Nothing used it.", e.getMessage());
            assertEquals(1, fake.seen.size());
        }
        try (var fake = new FakeHeaven(sandbox("queued"), sandbox("failed"))) {
            assertEquals("failed", assertThrows(SandboxFailedException.class, () -> fake.client().sandboxes().create()).state());
            assertEquals(2, fake.seen.size());
        }
        try (var fake = new FakeHeaven(sandbox("queued"))) {
            assertEquals("queued", fake.client().sandboxes().create(options().wait(false)).state());
            assertEquals(1, fake.seen.size());
        }
    }

    @Test
    void aBlockThatThrowsStillDeletesTheSandbox() {
        try (var fake = new FakeHeaven(sandbox("running"), DELETED)) {
            assertThrows(IllegalStateException.class, () -> {
                try (var box = fake.client().sandboxes().create()) {
                    throw new IllegalStateException(box.id());
                }
            });
            assertEquals(List.of("POST /v2/sandboxes", "DELETE /v2/sandboxes/s?wait_seconds=20"), fake.lines());
        }
    }

    /** The ways to a sandbox that somebody else began. */
    private static final Map<String, Function<Sandboxes, Sandbox>> LOOKUPS = Map.of("list", api -> api.list().get(0), "iterate", api -> api.iterate().iterator().next(),
            "ID", api -> api.get("s"), "name", api -> api.get("web"), "getOrCreate", api -> api.getOrCreate("web").sandbox());

    /** The answer to a lookup of a sandbox that is queued and has no run yet, and then {@code replies}. */
    private static FakeHeaven lookup(String way, Reply... replies) {
        var none = sandbox("queued", "run", null);
        var script = new ArrayList<Reply>();
        script.add(way.equals("list") || way.equals("iterate") ? json(200, fields("sandboxes", List.of(none.parsed()), "next_cursor", null)) : none);
        script.addAll(List.of(replies));
        return new FakeHeaven(script.toArray(Reply[]::new));
    }

    @Test
    void aSandboxThatWasFoundWithoutARunIsReadByItsIdUntilItHasOne() {
        String status = "GET /v2/sandboxes/s?wait_seconds=20";
        String run = "GET /v2/runs/r1?wait_seconds=20";
        LOOKUPS.forEach((way, find) -> {
            // The run stays the same one, also when an answer about it does not repeat it.
            try (var fake = lookup(way, sandbox("queued", "run", null), sandbox("starting", "run", "r1"), sandbox("starting", "run", null), sandbox("running", "run", "r1"))) {
                var found = find.apply(fake.client().sandboxes());
                assertNull(found.run(), way);
                var box = found.waitFor(Duration.ofSeconds(60));
                assertEquals(List.of("s", "running", "r1"), List.of(box.id(), box.state(), box.run()), way);
                assertEquals(List.of(status, status, run, run), fake.lines().stream().skip(1).toList(), way);
                assertEquals(List.of(0.0, 0.25, 0.5, 0.75), fake.seen.stream().skip(1).map(Seen::at).toList(), way);
                assertTrue(fake.seen.stream().allMatch(r -> r.method().equals("GET")), way);
            }
            // It can run, or be gone, by the first read.
            for (String state : List.of("running", "stopped", "deleted", "failed")) {
                try (var fake = lookup(way, sandbox(state, "run", "r1"))) {
                    assertEquals(state, find.apply(fake.client().sandboxes()).waitFor().state(), way);
                    assertEquals(List.of(status), fake.lines().stream().skip(1).toList(), way);
                }
            }
        });
    }

    @Test
    void aWaitWithoutARunEndsLikeAnyOtherAndChangesNothing() throws Exception {
        for (var find : LOOKUPS.entrySet()) {
            String way = find.getKey();
            try (var fake = lookup(way).fallback(r -> sandbox("queued", "run", null))) {
                var found = find.getValue().apply(fake.client().sandboxes());
                var late = assertThrows(SandboxTimeoutException.class, () -> found.waitFor(Duration.ofSeconds(3)), way);
                assertEquals(Arrays.asList("timeout", null, "s"), Arrays.asList(late.code(), late.run(), late.sandbox().id()), way);
                assertEquals(3, fake.now, 0.001, way);
                assertTrue(fake.seen.stream().allMatch(r -> r.method().equals("GET")), way);
                // The error's sandbox goes on in the same way.
                fake.fallback(r -> sandbox("running", "run", "r1"));
                assertEquals("running", late.sandbox().waitFor().state(), way);
            }
            for (var refused : List.of(refusal(403, "permission_missing", "permission", "status"), refusal(404, "not_found"))) {
                try (var fake = lookup(way, sandbox("queued", "run", null)).fallback(r -> refused)) {
                    var found = find.getValue().apply(fake.client().sandboxes());
                    var e = assertThrows(HeavenException.class, found::waitFor, way);
                    assertEquals(Arrays.asList(refused.status(), "It says why.", null, false), Arrays.asList(e.status(), e.getMessage(), e.run(), e.outcomeUnknown()), way);
                    assertEquals(3, fake.seen.size(), way);
                    assertTrue(fake.seen.stream().allMatch(r -> r.method().equals("GET")), way);
                }
            }
        }
        // Once the run is known, an error names it.
        try (var fake = lookup("ID", sandbox("starting", "run", "r1"), LOST)) {
            var found = fake.client().sandboxes().get("s");
            var e = assertThrows(HeavenException.class, found::waitFor);
            assertEquals(List.of("permission_missing", "r1", "GET /v2/runs/r1?wait_seconds=20"), List.of(e.code(), e.run(), fake.last().line()));
        }
        try (var fake = lookup("ID")) {
            var found = fake.client().sandboxes().get("s");
            assertEquals("interrupted", interrupt(fake, r -> sandbox("queued", "run", null), "GET", found::waitFor).code());
            assertTrue(fake.seen.stream().allMatch(r -> r.method().equals("GET")));
        }
    }

    /** Heaven names the run of every start that it accepts, so an answer without one is not taken for a success. */
    @Test
    void aChangeThatDoesNotSayWhichRunItBeganIsNotFollowed() {
        for (Function<Sandbox, Sandbox> change : List.<Function<Sandbox, Sandbox>>of(Sandbox::start, Sandbox::resume,
                box -> box.fork(options().wait(false)).waitFor(), box -> box.api.create(options().wait(false)).waitFor())) {
            try (var fake = new FakeHeaven(sandbox("stopped"), sandbox("queued", "run", null))) {
                var box = fake.client().sandboxes().get("s");
                assertEquals("no_answer", assertThrows(HeavenException.class, () -> change.apply(box)).code());
                assertEquals(2, fake.seen.size());
            }
        }
    }

    private record Change(String action, String goal, Function<Sandbox, Sandbox> send, Map<String, Object> body) {}

    @Test
    void eachChangeEndsInItsOwnStateOrSaysWhyNot() {
        for (var c : List.of(
                new Change("start", "running", box -> box.start(options().stopAfterSeconds(60).discardMemory(true)),
                        Map.of("stop_after_seconds", 60, "discard_memory", true)),
                new Change("stop", "stopped", Sandbox::stop, Map.of()),
                new Change("pause", "paused", Sandbox::pause, Map.of()),
                new Change("resume", "running", Sandbox::resume, Map.of()),
                new Change("fork", "running", box -> box.fork(options().name("copy")), Map.of("name", "copy", "source_run", "r")))) {
            try (var fake = new FakeHeaven(sandbox("stopped"), sandbox(c.goal),
                    sandbox("failed", "reason", Map.of("code", "start_failed", "message", "Heaven could not start it.")))) {
                var box = fake.client().sandboxes().get("s");
                assertEquals(c.goal, c.send.apply(box).state());
                assertEquals("POST /v2/sandboxes/s/" + c.action, fake.last().line());
                assertEquals(c.body, fake.last().json());
                var e = assertThrows(SandboxFailedException.class, () -> c.send.apply(box));
                assertEquals("Sandbox s is failed, not " + c.goal + ". Heaven could not start it.", e.getMessage());
                assertEquals(List.of("sandbox_failed", "start_failed"), List.of(e.code(), e.sandbox().reason().code()));
            }
        }
        try (var fake = new FakeHeaven(sandbox("failed"), sandbox("failed"))) {
            var box = fake.client().sandboxes().get("s");
            assertEquals("failed", box.delete().state());
            assertThrows(IllegalArgumentException.class, () -> box.stop(options().size("large")));
            assertEquals(2, fake.seen.size());
        }
    }

    @Test
    void aWaitThatTimedOutGoesOnFromItsSandbox() {
        try (var fake = new FakeHeaven(sandbox("running"), sandbox("stopping"), sandbox("stopped"))) {
            var box = fake.client().sandboxes().get("s");
            var e = assertThrows(SandboxTimeoutException.class, () -> box.stop(options().timeout(Duration.ZERO)));
            assertEquals("stopped", e.sandbox().waitFor().state());
            assertEquals(List.of("POST /v2/sandboxes/s/stop", "GET /v2/runs/r?wait_seconds=20"), fake.lines().subList(1, 3));
        }
    }

    @Test
    void execWaitsAsLongAsTheCommandRunsWithoutRunningItTwice() {
        try (var fake = new FakeHeaven(sandbox("running"), DROP)) {
            fake.fallback(r -> {
                fake.now += 20; // Held for as long as it was asked to.
                return fake.seen.size() < 40 ? job("running") : job("finished", "exit_code", 7, "stdout", "out\n", "stderr", "err\n");
            });
            var result = fake.client().sandboxes().get("s").exec("make", options().idempotencyKey("j"));
            assertTrue(fake.now > 700, "it gave up early");
            assertEquals(List.of("j", 7, "out\n", "err\n"), List.of(result.id(), result.exitCode(), result.stdout(), result.stderr()));
            for (var sent : fake.seen.subList(1, 3)) {
                assertEquals("POST /v2/sandboxes/s/exec", sent.line());
                // One second gets most commands done in one request. Longer ones are read by their ID.
                assertEquals(Map.of("command", "make", "wait_seconds", 1), sent.json());
                assertEquals("j", sent.key());
            }
            assertEquals(List.of("GET /v2/sandboxes/s/jobs/j?wait_seconds=20"), fake.lines().stream().skip(3).distinct().toList());
        }
    }

    @Test
    void aTimeLimitEndsOnlyTheWait() {
        try (var fake = new FakeHeaven(sandbox("running")).fallback(r -> job("running"))) {
            var box = fake.client().sandboxes().get("s");
            var e = assertThrows(SandboxTimeoutException.class, () -> box.exec("sleep 9", options().timeout(Duration.ofMillis(3500))));
            assertEquals("running", e.command().state());
            assertEquals(3.5, fake.now, 0.001);
            assertEquals(1, fake.seen.get(1).json().get("wait_seconds"));
            for (int i = 2; i < fake.seen.size(); i++) {
                var r = fake.seen.get(i);
                assertEquals("GET", r.method());
                assertTrue(r.at() - fake.seen.get(i - 1).at() >= 0.2499, "polled too fast");
                String hold = r.one("wait_seconds");
                assertTrue(hold == null || Integer.parseInt(hold) + 1 <= 3.5 - r.at());
            }
        }
    }

    @Test
    void aCommandWithoutAResultSaysSoAndKeepsItsId() {
        try (var fake = new FakeHeaven(sandbox("running"),
                job("unknown", "reason", Map.of("code", "result_lost", "message", "Heaven lost the result of this command.")),
                job("running"), LOST)) {
            var box = fake.client().sandboxes().get("s");
            var failed = assertThrows(SandboxFailedException.class, () -> box.exec("make"));
            assertEquals("Command j has no exit code. Heaven lost the result of this command.", failed.getMessage());
            assertEquals(List.of("job_failed", "j", "unknown"), List.of(failed.code(), failed.job(), failed.state()));
            var e = assertThrows(HeavenException.class, () -> box.exec("make"));
            assertEquals(List.of("permission_missing", "j"), List.of(e.code(), e.job()));
        }
    }

    @Test
    void outputThatIsNotTextKeepsItsBytesAndAStreamGoesOn() {
        try (var fake = new FakeHeaven(sandbox("running"), job("running"), job("running", "encoding", "base64", "stdout", "/w==", "next", "3.0"),
                job("running", "next", "3.0"), job("finished", "stdout", "a", "stderr", "é", "next", "4.2"),
                job("finished", "stdout", "b", "next", "5.2"), job("finished", "next", "5.2"))) {
            var chunks = new ArrayList<SandboxJob>();
            fake.client().sandboxes().get("s").exec("cmd", options().wait(false)).stream("2.0", chunks::add);
            assertEquals(3, chunks.size());
            assertArrayEquals(new byte[] {-1}, chunks.get(0).stdoutRaw());
            assertEquals(List.of("a", "é"), List.of(chunks.get(1).stdout(), chunks.get(1).stderr()));
            // A finished command can have more output than one answer holds.
            assertEquals("b", chunks.get(2).stdout());
            assertEquals(List.of("2.0", "3.0", "3.0", "4.2", "5.2"), fake.seen.stream().skip(2).map(r -> r.one("after")).toList());
            // Heaven holds each read until there is output.
            assertEquals(List.of("GET /v2/sandboxes/s/jobs/j/logs?wait_seconds=20"), fake.lines().stream().skip(2).distinct().toList());
        }
    }

    @Test
    void listReadsEveryPageAndPassesTheFiltersOn() {
        try (var fake = new FakeHeaven(
                json(200, fields("sandboxes", List.of(sandbox("running", "sandbox", "a").parsed()), "next_cursor", "more")),
                json(200, fields("sandboxes", List.of(sandbox("paused", "sandbox", "b").parsed()), "next_cursor", null)))) {
            var boxes = fake.client().sandboxes().list(List.of("running", "paused"), Map.of("team", "web"));
            assertEquals(List.of("a", "b"), boxes.stream().map(Sandbox::id).toList());
            assertEquals(Map.of("state", List.of("running,paused"), "limit", List.of("200"), "label", List.of("team:web")), fake.seen.get(0).query());
            assertEquals("more", fake.last().one("cursor"));
            assertEquals("running,paused", fake.last().one("state"));
        }
    }

    @Test
    void aSnapshotWaitsForTheStopAndForTheCopy() {
        var uploads = new AtomicInteger(9);
        try (var fake = new FakeHeaven(sandbox("running"), sandbox("stopping")).fallback(r -> {
            if (r.path().equals("/v2/runs/r")) return sandbox("stopped");
            return uploads.getAndDecrement() > 0 ? refusal(409, "snapshot_uploading", "retry_after_seconds", 1)
                    : json(200, Map.of("snapshot", "base", "state", "ready"));
        })) {
            var stopping = fake.client().sandboxes().get("s").stop(options().wait(false));
            assertEquals("ready", stopping.snapshot("base", options().idempotencyKey("pin")).get("state"));
            for (var sent : fake.seen.subList(3, fake.seen.size())) {
                assertEquals(Map.of("snapshot", "base", "source_run", "r"), sent.json());
                assertEquals("pin", sent.key());
            }
            uploads.set(1000);
            assertThrows(SandboxTimeoutException.class, () -> stopping.snapshot("slow", options().timeout(Duration.ofSeconds(20))));
        }
    }

    @Test
    void filesTransfersAndPreviewsKeepTheirBytesAndFields() {
        try (var fake = new FakeHeaven(sandbox("running"), json(200, Map.of("bytes", 1)), raw(200, "\0hi", "application/octet-stream"),
                json(200, Map.of("run", "r", "size", 2, "offset", 2, "data", "/wA=")),
                json(200, Map.of("name", "p", "revision", 1)), json(200, Map.of("withdrawn", true)))) {
            var box = fake.client().sandboxes().get("s");
            String path = "/a b&path=/etc?x#y";
            assertEquals(1, box.writeFile(path, new byte[] {-1}));
            assertArrayEquals(new byte[] {-1}, fake.last().body());
            assertEquals(Map.of("path", List.of(path)), fake.last().query());
            assertEquals("application/octet-stream", fake.last().header("Content-Type"));
            assertArrayEquals(new byte[] {0, 'h', 'i'}, box.readFile(path));
            Map<String, Object> step = Map.of("id", "t", "direction", "download", "step", "chunk", "path", "/work/a");
            assertArrayEquals(new byte[] {-1, 0}, (byte[]) box.transfer(step, "r", new byte[] {1}).get("data"));
            assertEquals(Map.of("transfer", step, "run", "r", "data", "AQ=="), fake.last().json());
            assertEquals("p", box.preview(3000, "link", 60).get("name"));
            assertEquals(Map.of("port", 3000, "visibility", "link", "expires_in_seconds", 60), fake.last().json());
            assertTrue(box.withdraw("p", 1));
            assertEquals("POST /v2/sandboxes/s/previews/withdraw", fake.last().line());
        }
    }

    @Test
    void aNameThatCouldChangeTheAddressIsRefusedBeforeAnythingIsSent() {
        try (var fake = new FakeHeaven(sandbox("running"))) {
            var api = fake.client().sandboxes();
            var box = api.get("s");
            for (String bad : List.of("", "../x", "a/b", "..", "https://evil.example", "a?b", "a#b", "a%2fb", "é", "x".repeat(65), "a\n")) {
                for (Executable call : List.<Executable>of(() -> api.get(bad), () -> api.getRun(bad), () -> api.deleteSnapshot(bad),
                        () -> box.result(bad), () -> box.logs(bad, null), () -> box.exec("true", options().idempotencyKey(bad)))) {
                    assertThrows(IllegalArgumentException.class, call, bad);
                }
            }
            assertEquals(1, fake.seen.size());
        }
    }
}
