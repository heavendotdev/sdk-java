package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Whether an error leaves it open if the change was made. */
@Timeout(20)
class OutcomeTest {
    private static final String KEY = "mine";
    private static final Reply AWAY = refusal(503, "unavailable", "retry_after_seconds", 1);
    private static final Reply BUSY = refusal(429, "too_many_requests", "retry_after_seconds", 1);
    private static final Reply REFUSED = refusal(409, "wrong_state", "state", "paused");
    /** Heaven refuses a repeat and knows that an earlier try went out. */
    private static final Reply REFUSED_AFTER = refusal(409, "wrong_state", "state", "paused", "outcome_unknown", true);
    private static final Reply GARBLED = raw(200, "{\"sandbox\":", "application/json");

    private record Change(String name, BiConsumer<Sandbox, SandboxOptions> send) {}

    private static final List<Change> CHANGES = List.of(new Change("create", (box, o) -> box.api.create(o)), new Change("stop", Sandbox::stop),
            new Change("exec", (box, o) -> box.exec("make", o)), new Change("mkdir", (box, o) -> box.fs().mkdir("/a", o)),
            new Change("writeFile", (box, o) -> box.writeFile("/a", "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8), o)));

    private static SandboxOptions options() {
        return new SandboxOptions().wait(false);
    }

    private static HeavenException thrown(FakeHeaven fake, Consumer<Sandbox> call) {
        var box = fake.client().sandboxes().get("s");
        return assertThrows(HeavenException.class, () -> call.accept(box));
    }

    /** What a change ends with when Heaven answers it with {@code replies}, and then only with the last of them. */
    private static void check(boolean unknown, String code, Integer status, int tries, Reply... replies) {
        for (var c : CHANGES) {
            String what = c.name + ", " + code;
            var script = new Reply[replies.length + 1];
            script[0] = sandbox("running");
            System.arraycopy(replies, 0, script, 1, replies.length);
            try (var fake = new FakeHeaven(script).fallback(r -> replies[replies.length - 1])) {
                var e = thrown(fake, box -> c.send.accept(box, options().idempotencyKey(KEY)));
                assertEquals(Arrays.asList(code, status, KEY, unknown), Arrays.asList(e.code(), e.status(), e.idempotencyKey(), e.outcomeUnknown()), what);
                assertEquals(unknown && c.name.equals("exec") ? KEY : null, e.job(), what);
                assertEquals(tries, fake.seen.size() - 1, what);
                assertTrue(fake.seen.stream().skip(1).allMatch(r -> KEY.equals(r.key())), what);
                assertEquals(1, fake.seen.stream().skip(1).map(Seen::json).distinct().count(), what + ": a repeat was not the same request");
            }
        }
    }

    @Test
    void aChangeThatMayHaveBeenMadeSaysSoWithTheLastCode() {
        check(true, "unavailable", 503, 4, AWAY);
        check(true, "unavailable", 503, 1, refusal(503, "unavailable"));
        check(true, "no_answer", null, 4, DROP);
        check(true, "no_answer", 200, 4, GARBLED);
        // One lost try is enough, whatever Heaven says to a later one.
        check(true, "too_many_requests", 429, 4, DROP, BUSY);
        check(true, "too_many_starts", 429, 2, DROP, refusal(429, "too_many_starts"));
        check(true, "wrong_state", 409, 2, DROP, REFUSED);
        check(true, "wrong_state", 409, 3, AWAY, BUSY, REFUSED);
        check(true, "insufficient_credit", 402, 2, GARBLED, refusal(402, "insufficient_credit"));
        // The sandbox did not confirm it, so the same request would not help.
        check(true, "outcome_unknown", 409, 1, refusal(409, "outcome_unknown"));
    }

    @Test
    void heavenCanSayThatAnEarlierTryWentOut() {
        check(true, "wrong_state", 409, 1, REFUSED_AFTER);
        check(true, "permission_missing", 403, 1, refusal(403, "permission_missing", "outcome_unknown", true));
        check(true, "too_many_requests", 429, 4, refusal(429, "too_many_requests", "retry_after_seconds", 1, "outcome_unknown", true));
        // A later refusal does not take it back.
        check(true, "wrong_state", 409, 2, refusal(429, "too_many_requests", "retry_after_seconds", 1, "outcome_unknown", true), REFUSED);
        // Only true says so. The rest is what it was.
        for (Object other : Arrays.asList(false, null, "true", 1, Map.of(), List.of(true))) check(false, "wrong_state", 409, 1, refusal(409, "wrong_state", "outcome_unknown", other));
        check(true, "wrong_state", 409, 2, DROP, refusal(409, "wrong_state", "outcome_unknown", false));
        check(false, "wrong_state", 409, 1, json(409, Map.of("outcome_unknown", true, "error", Map.of("code", "wrong_state", "message", "It says why."))));
    }

    /** The program sent the command, lost the answer and sends it again. Nothing in the second call was lost. */
    @Test
    void aCommandThatIsSentAgainAndRefusedAtOnceStillHasItsId() {
        try (var fake = new FakeHeaven(sandbox("running"), DROP, REFUSED_AFTER, REFUSED)) {
            var box = fake.client(0).sandboxes().get("s");
            var lost = assertThrows(HeavenException.class, () -> box.exec("make", options().idempotencyKey(KEY)));
            assertEquals(List.of("no_answer", true, KEY), List.of(lost.code(), lost.outcomeUnknown(), lost.job()));
            var again = assertThrows(HeavenException.class, () -> box.exec("make", options().idempotencyKey(lost.idempotencyKey())));
            assertEquals(Arrays.asList("wrong_state", 409, "paused", true, KEY, KEY, true), Arrays.asList(again.code(), again.status(), again.state(),
                    again.outcomeUnknown(), again.job(), again.idempotencyKey(), again.details().get("outcome_unknown")));
            var plain = assertThrows(HeavenException.class, () -> box.exec("make", options().idempotencyKey("other")));
            assertEquals(Arrays.asList("wrong_state", 409, false, null, "other"),
                    Arrays.asList(plain.code(), plain.status(), plain.outcomeUnknown(), plain.job(), plain.idempotencyKey()));
            assertEquals(4, fake.seen.size());
        }
    }

    @Test
    void aStepOrInputThatHeavenSaysWentOutHasNoKey() {
        for (var reply : List.of(REFUSED_AFTER, REFUSED)) {
            try (var fake = new FakeHeaven(sandbox("running")).fallback(r -> r.path().endsWith("/exec") ? job("running", "stdin_open", true) : reply)) {
                var box = fake.client().sandboxes().get("s");
                var job = box.exec("cat", options().stdinOpen(true));
                for (Consumer<Sandbox> call : List.<Consumer<Sandbox>>of(b -> b.transfer(Map.of("direction", "upload", "step", "commit"), "r", null),
                        b -> job.writeStdin("a"))) {
                    byFields(assertThrows(HeavenException.class, () -> call.accept(box)), reply == REFUSED_AFTER, null);
                }
            }
        }
    }

    @Test
    void aPlainRefusalLeavesNothingOpen() {
        check(false, "wrong_state", 409, 1, REFUSED);
        check(false, "too_many_requests", 429, 4, BUSY);
        check(false, "permission_missing", 403, 2, BUSY, refusal(403, "permission_missing"));
    }

    @Test
    void aReadIsNeverInDoubt() {
        for (var read : List.<Consumer<Sandbox>>of(box -> box.api.get("s"), box -> box.api.list(), box -> box.result("j"), box -> box.readFile("/a"),
                box -> box.fs().stat("/a"), box -> box.fs().list("/").toList(), box -> box.transfer(Map.of("direction", "download", "step", "start"), null, null))) {
            for (var reply : List.of(DROP, AWAY, GARBLED, REFUSED_AFTER)) {
                try (var fake = new FakeHeaven(sandbox("running"), reply).fallback(r -> REFUSED)) {
                    var box = fake.client().sandboxes().get("s");
                    try {
                        read.accept(box); // The bytes of a file are whatever came.
                    } catch (HeavenException e) {
                        assertEquals(List.of("wrong_state", false), List.of(e.code(), e.outcomeUnknown()));
                    }
                }
            }
        }
    }

    @Test
    void aCopyIsOnlyInDoubtOnceItIsPutInPlace(@TempDir Path folder) {
        try (var fake = new FakeHeaven(sandbox("running")).fallback(r -> DROP)) {
            var box = fake.client().sandboxes().get("s");
            for (Consumer<Sandbox> copy : List.<Consumer<Sandbox>>of(b -> b.upload(folder, "app"), b -> b.download("app", folder.resolve("new")))) {
                var e = assertThrows(HeavenException.class, () -> copy.accept(box));
                assertEquals("no_answer", e.code());
                byFields(e, false, "Try again in a moment");
            }
            assertTrue(assertThrows(HeavenException.class, () -> box.transfer(Map.of("direction", "upload", "step", "commit"), "r", null)).outcomeUnknown());
        }
        try (var fake = new FakeHeaven(sandbox("running")).fallback(r -> "commit".equals(Fields.map(r.json(), "transfer").get("step")) ? DROP
                : json(200, fields("run", "r", "offset", 0, "size", 0)))) {
            var e = assertThrows(HeavenException.class, () -> fake.client().sandboxes().get("s").upload(folder, "app"));
            assertEquals("no_answer", e.code());
            byFields(e, true, "Look at them in the sandbox");
        }
        // The sandbox began to put the files in place, and then refuses to say more.
        var commits = new java.util.concurrent.atomic.AtomicInteger();
        try (var fake = new FakeHeaven(sandbox("running")).fallback(r -> !"commit".equals(Fields.map(r.json(), "transfer").get("step"))
                ? json(200, fields("run", "r", "offset", 0, "size", 0))
                : commits.getAndIncrement() == 0 ? json(200, fields("run", "r", "offset", 0, "size", 0, "growing", true)) : REFUSED)) {
            var e = assertThrows(HeavenException.class, () -> fake.client().sandboxes().get("s").upload(folder, "app"));
            assertEquals("wrong_state", e.code());
            byFields(e, true, null);
        }
    }

    @Test
    void aRequestThatNeverReachedHeavenIsNotInDoubt() throws IOException {
        int port;
        try (var closed = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = closed.getLocalPort();
        }
        try (var fake = new FakeHeaven()) {
            var client = Heaven.builder().apiKey("k").baseUrl("http://127.0.0.1:" + port).build();
            client.clock = fake.clock();
            var e = assertThrows(HeavenException.class, () -> client.sandboxes().create(options().idempotencyKey(KEY)));
            assertEquals(List.of("no_answer", KEY, false), List.of(e.code(), e.idempotencyKey(), e.outcomeUnknown()));
            assertEquals("The connection to Heaven failed. Try again in a moment.", e.getMessage());
        }
    }

    @Test
    void anInterruptBetweenTriesKnowsWhatTheTriesBeforeItSaid() {
        for (var reply : List.of(DROP, BUSY)) {
            try (var fake = new FakeHeaven(reply)) {
                var client = fake.client();
                client.clock = new Heaven.Clock() {
                    @Override
                    public void sleep(Duration d) throws InterruptedException { throw new InterruptedException(); }
                };
                var e = assertThrows(HeavenException.class, () -> client.sandboxes().create(options().idempotencyKey(KEY)));
                assertTrue(Thread.interrupted(), "the interrupt was lost");
                assertEquals(List.of("interrupted", KEY, reply == DROP), List.of(e.code(), e.idempotencyKey(), e.outcomeUnknown()));
                assertEquals(reply == DROP, e.getMessage().contains("may or may not"), e.getMessage());
            }
        }
    }

    @Test
    void aSnapshotThatIsAskedForAgainAndAgainRemembersALostAnswer() {
        var uploading = refusal(409, "snapshot_uploading", "retry_after_seconds", 1);
        for (var first : List.of(DROP, uploading)) {
            try (var fake = new FakeHeaven(sandbox("stopped"), first).fallback(r -> uploading)) {
                // Without retries of a random length, no try begins with next to no time left. That one would be lost for real.
                var box = fake.client(first == DROP ? 3 : 0).sandboxes().get("s");
                var e = assertThrows(SandboxTimeoutException.class,
                        () -> box.snapshot("base", new SandboxOptions().timeout(Duration.ofMinutes(1)).idempotencyKey(KEY)));
                assertEquals(List.of(KEY, first == DROP), List.of(e.idempotencyKey(), e.outcomeUnknown()));
            }
        }
    }

    @Test
    void anAnswerThatDoesNotSayWhatWasMadeKeepsTheKey() {
        try (var fake = new FakeHeaven(sandbox("running")).fallback(r -> json(200, Map.of("later", 1)))) {
            var box = fake.client().sandboxes().get("s");
            for (Consumer<Sandbox> call : List.<Consumer<Sandbox>>of(b -> b.api.create(), b -> b.fork(), b -> b.exec("make"), b -> b.writeFile("/a", new byte[1]),
                    b -> b.withdraw("p", 1))) {
                var e = assertThrows(HeavenException.class, () -> call.accept(box));
                assertEquals(List.of("no_answer", fake.last().key(), true), List.of(e.code(), e.idempotencyKey(), e.outcomeUnknown()));
                assertEquals(fake.last().path().endsWith("/exec") ? fake.last().key() : null, e.job());
            }
        }
    }

    @Test
    void theCallsWithoutOptionsSendTheSameAsBefore() {
        try (var fake = new FakeHeaven(sandbox("running"), json(200, Map.of("bytes", 0)), json(200, Map.of("url", "https://p.example/")),
                json(200, Map.of("withdrawn", true, "pending", false)), sandbox("paused"), json(200, Map.of("snapshot", "base")))) {
            var api = fake.client().sandboxes();
            var box = api.get("s");
            assertEquals(0, box.writeFile("/a", new byte[0]));
            assertEquals("application/octet-stream", fake.last().header("Content-Type"));
            assertEquals(0, fake.last().body().length);
            box.preview(1, "public", null);
            assertEquals(Map.of("port", 1, "visibility", "public"), fake.last().json());
            assertTrue(box.withdraw("p", 1));
            box.cancel();
            assertEquals(Map.of(), fake.last().json());
            api.deleteSnapshot("base");
            assertEquals(0, fake.last().body().length);
            assertNull(fake.last().header("Content-Type"));
            assertEquals(5, fake.seen.stream().map(Seen::key).filter(k -> k != null).distinct().count(), "each change has a key of its own");
            // An option that would do nothing is refused.
            for (Consumer<SandboxOptions> call : List.<Consumer<SandboxOptions>>of(o -> box.writeFile("/a", new byte[0], o), o -> box.preview(1, "public", null, o),
                    o -> box.withdraw("p", 1, o), box::cancel, o -> api.deleteSnapshot("base", o))) {
                assertThrows(IllegalArgumentException.class, () -> call.accept(options().name("web")));
            }
            assertEquals(6, fake.seen.size());
        }
    }

    @Test
    void everyTryOfAWriteSendsTheBytesThatItWasCalledWith() {
        byte[] bytes = {1, 2};
        try (var fake = new FakeHeaven(sandbox("running"), DROP, json(200, Map.of("bytes", 2)))) {
            var client = fake.client();
            var box = client.sandboxes().get("s");
            client.clock = new Heaven.Clock() {
                @Override
                public void sleep(Duration d) { bytes[0] = 9; } // The caller uses its buffer again.
            };
            assertEquals(2, box.writeFile("/a", bytes, options().idempotencyKey(KEY)));
            for (var r : fake.seen.subList(1, 3)) {
                assertArrayEquals(new byte[] {1, 2}, r.body());
                assertEquals(KEY, r.key());
            }
        }
    }

    /** What an error advises without a key, which would not help. */
    private static void byFields(HeavenException e, boolean unknown, String advice) {
        assertNull(e.idempotencyKey(), e.getMessage());
        assertEquals(unknown, e.outcomeUnknown(), e.getMessage());
        assertFalse(e.getMessage().contains("idempotency key"), e.getMessage());
        if (advice != null) assertTrue(e.getMessage().contains(advice), e.getMessage());
    }

    @Test
    void inputAndCopiesAdviseTheSameFieldsAndNoKey() {
        var taken = json(200, fields("sandbox", "s", "job", "j", "offset", 2, "closed", false));
        // A lost answer, then a refusal: some of the data may have arrived.
        try (var fake = new FakeHeaven(sandbox("running"), job("running"), DROP, REFUSED, taken).fallback(r -> DROP)) {
            var job = fake.client().sandboxes().get("s").exec("cat", options().stdinOpen(true));
            byFields(assertThrows(HeavenException.class, () -> job.writeStdin("ab")), true, null);
            assertEquals(2, job.writeStdin("ab"));
            assertEquals(1, fake.seen.stream().skip(2).map(Seen::json).distinct().count(), "a repeat was not the same request");
            byFields(assertThrows(HeavenException.class, () -> job.writeStdin(new byte[] {99}, Duration.ofSeconds(1))), true, "Write the same data again");
        }
        try (var fake = new FakeHeaven(sandbox("running"), job("running")).fallback(r -> r.path().endsWith("/input") ? DROP : job("running"))) {
            var box = fake.client().sandboxes().get("s");
            var job = box.exec("cat", options().stdinOpen(true));
            byFields(assertThrows(HeavenException.class, () -> job.closeStdin()), true, null);
            // A question about the input leaves nothing open.
            byFields(assertThrows(HeavenException.class, () -> box.result("j").stdinStatus()), false, "Try again in a moment");
        }
        // It refused the first part, so nothing arrived. After a part that did, some of the data has.
        byte[] two = new byte[Contract.MAX_INPUT_BYTES + 1];
        for (boolean some : new boolean[] {false, true}) {
            var first = json(200, fields("sandbox", "s", "job", "j", "offset", Contract.MAX_INPUT_BYTES, "closed", false));
            try (var fake = new FakeHeaven(sandbox("running"), job("running"), some ? first : REFUSED).fallback(r -> REFUSED)) {
                var job = fake.client().sandboxes().get("s").exec("cat", options().stdinOpen(true));
                byFields(assertThrows(HeavenException.class, () -> job.writeStdin(two)), some, null);
            }
        }
        // A step says by its ID and offset what it is.
        try (var fake = new FakeHeaven(sandbox("running")).fallback(r -> DROP)) {
            var box = fake.client().sandboxes().get("s");
            byFields(assertThrows(HeavenException.class, () -> box.transfer(Map.of("direction", "upload", "step", "chunk", "id", "i", "offset", 0), "r", new byte[1])),
                    true, "same id, offset and run");
            byFields(assertThrows(HeavenException.class, () -> box.transfer(Map.of("direction", "download", "step", "chunk", "id", "i", "offset", 0), "r", null)),
                    false, "Try again in a moment");
        }
    }

    @Test
    void theNextChangeStartsWithoutDoubt() {
        try (var fake = new FakeHeaven(sandbox("running"), DROP, REFUSED, REFUSED)) {
            var fs = fake.client().sandboxes().get("s").fs();
            assertTrue(assertThrows(HeavenException.class, () -> fs.remove("/a")).outcomeUnknown());
            assertFalse(assertThrows(HeavenException.class, () -> fs.remove("/a")).outcomeUnknown());
        }
    }
}
