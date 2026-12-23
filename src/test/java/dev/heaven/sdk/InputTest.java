package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

/** Input that goes to a command while it runs. */
@Timeout(20)
class InputTest {
    private static SandboxOptions open() {
        return new SandboxOptions().stdinOpen(true).wait(false);
    }

    /**
     * A command's input as the sandbox keeps it. It skips what it has, takes
     * nothing after a gap, and takes no more than {@code room} at a time.
     */
    private static final class Guest implements Function<Seen, Reply> {
        final ByteArrayOutputStream got = new ByteArrayOutputStream();
        final AtomicInteger inside = new AtomicInteger();
        final AtomicInteger most = new AtomicInteger();
        volatile int room = Integer.MAX_VALUE;
        /** The command stops reading once it has this many bytes. */
        volatile int enough = Integer.MAX_VALUE;
        volatile IntPredicate lost = n -> false;
        /** The command has ended, so nobody knows how much it had. */
        volatile boolean ended;
        /** How many requests to end the input change nothing. */
        int busy;
        boolean closed;
        int requests;

        @Override
        public Reply apply(Seen r) {
            if (!r.path().endsWith("/input")) return job("running");
            most.accumulateAndGet(inside.incrementAndGet(), Math::max);
            try {
                return input(r.json());
            } finally {
                inside.decrementAndGet();
            }
        }

        private synchronized Reply input(Map<String, Object> in) {
            byte[] data = Base64.getDecoder().decode((String) in.get("data"));
            long offset = ((Number) in.get("offset")).longValue();
            if (ended) return taken(offset, true);
            if (Boolean.TRUE.equals(in.get("end")) && busy-- > 0) return taken(got.size(), false);
            long skip = got.size() - offset;
            if (!closed && skip >= 0) {
                int take = (int) Math.min(Math.min(room, enough - got.size()), Math.max(0, data.length - skip));
                if (take > 0) got.write(data, (int) skip, take);
                closed = got.size() >= enough || Boolean.TRUE.equals(in.get("end")) && skip + take >= data.length;
            }
            return lost.test(requests++) ? DROP : taken(got.size(), closed);
        }
    }

    private static Reply taken(long offset, boolean closed) {
        return json(200, fields("sandbox", "s", "job", "j", "offset", offset, "closed", closed));
    }

    private static List<Seen> inputs(FakeHeaven fake) {
        synchronized (fake.seen) {
            return fake.seen.stream().filter(r -> r.path().endsWith("/input")).toList();
        }
    }

    private static String code(Executable call) {
        var e = assertThrows(HeavenException.class, call);
        assertEquals("j", e.job());
        return e.code();
    }

    @Test
    void aSlowReaderAndLostAnswersGiveTheCommandEachByteOnce() {
        byte[] data = new byte[1_300_000];
        new Random(1).nextBytes(data);
        var guest = new Guest();
        guest.room = 300_000;
        guest.lost = n -> n % 3 == 1;
        try (var fake = new FakeHeaven(sandbox("running")).fallback(guest)) {
            var job = fake.client().sandboxes().get("s").exec("cat", open().stdinTimeoutSeconds(60));
            assertEquals(Map.of("command", "cat", "stdin_open", true, "stdin_timeout_seconds", 60), fake.last().json());
            assertEquals(data.length, job.writeStdin(data));
            assertEquals(data.length + 4, job.writeStdin("é!\n"));
            job.closeStdin();
            int sent = fake.seen.size();
            job.closeStdin();
            assertEquals(sent, fake.seen.size(), "a repeated close was sent");
            byte[] all = Arrays.copyOf(data, data.length + 4);
            System.arraycopy("é!\n".getBytes(StandardCharsets.UTF_8), 0, all, data.length, 4);
            assertArrayEquals(all, guest.got.toByteArray());
            assertTrue(guest.closed);
            assertEquals(1, fake.seen.stream().filter(r -> r.path().endsWith("/exec")).count(), "the command ran twice");
            for (var r : inputs(fake)) {
                assertEquals("POST /v2/sandboxes/s/jobs/j/input", r.line());
                assertNull(r.key(), "the offset is what makes a repeat safe");
                assertTrue(Base64.getDecoder().decode((String) r.json().get("data")).length <= 512 * 1024);
            }
        }
    }

    @Test
    void aWriteThatTimedOutGoesOnWithTheSameDataOnly() {
        var guest = new Guest();
        guest.room = 0;
        try (var fake = new FakeHeaven(sandbox("running")).fallback(guest)) {
            var job = fake.client().sandboxes().get("s").exec("cat", open());
            var late = assertThrows(SandboxTimeoutException.class, () -> job.writeStdin(new byte[] {1, 2, 3}, Duration.ofSeconds(2)));
            assertEquals(List.of("j", "running"), List.of(late.job(), late.command().state()));
            assertTrue(late.getMessage().contains("Write the same data again"), late.getMessage());
            assertEquals(2, fake.now, 0.001);
            int sent = fake.seen.size();
            assertEquals("stdin_conflict", code(() -> job.writeStdin(new byte[] {1, 3})));
            assertEquals("stdin_conflict", code(job::closeStdin));
            assertEquals(sent, fake.seen.size());
            // The command takes it all, but no answer comes back before the time is up.
            guest.room = Integer.MAX_VALUE;
            guest.lost = n -> true;
            assertThrows(SandboxTimeoutException.class, () -> job.writeStdin(new byte[] {1, 2, 3}, Duration.ofSeconds(2)));
            guest.lost = n -> false;
            // Neither says that the caller knows what became of the write.
            assertEquals(3, job.writeStdin(new byte[0]));
            assertEquals(new SandboxStdin(3, false), job.stdinStatus());
            for (var other : List.of(new byte[] {4, 5}, new byte[] {1, 2, 4}, new byte[] {9, 2, 3, 4})) {
                assertEquals("stdin_conflict", code(() -> job.writeStdin(other)));
            }
            assertEquals("stdin_conflict", code(() -> job.writeStdinAt(1, new byte[] {9})));
            assertEquals("stdin_conflict", code(job::closeStdin));
            // The same bytes can come in other pieces. The input is whole again only after the last one.
            assertEquals(3, job.writeStdin(new byte[] {1, 2}));
            assertEquals("stdin_conflict", code(job::closeStdin));
            assertEquals(3, job.writeStdin(new byte[] {3}));
            assertEquals(5, job.writeStdin(new byte[] {4, 5}));
            job.closeStdin();
            assertArrayEquals(new byte[] {1, 2, 3, 4, 5}, guest.got.toByteArray());
            assertTrue(fake.seen.stream().noneMatch(r -> r.path().endsWith("/cancel")), "a timeout cancelled the command");
        }
    }

    @Test
    void anInterruptEndsTheWriteAndTheSameDataGoesOn() throws Exception {
        var guest = new Guest();
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var fake = new FakeHeaven(sandbox("running"))) {
            fake.fallback(r -> {
                var answer = guest.apply(r); // The command has it before the interrupt.
                if (r.path().endsWith("/input") && held.getCount() > 0) {
                    held.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return answer;
            });
            var job = fake.client().sandboxes().get("s").exec("cat", open());
            var thrown = new AtomicReference<Throwable>();
            var flag = new AtomicReference<Boolean>();
            var thread = new Thread(() -> {
                try {
                    job.writeStdin("once");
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
            var e = assertInstanceOf(HeavenException.class, thrown.get());
            assertEquals(List.of("interrupted", "j"), List.of(e.code(), e.job()));
            assertTrue(flag.get(), "the interrupt was lost");

            int sent = inputs(fake).size();
            Thread.currentThread().interrupt();
            assertEquals("interrupted", code(() -> job.writeStdin("once")));
            assertTrue(Thread.interrupted(), "the interrupt was lost");
            assertEquals(sent, inputs(fake).size(), "an interrupted thread sent input");

            assertEquals(4, job.writeStdin("once"));
            assertEquals("once", guest.got.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void aCommandThatStopsReadingSaysSoAndIsNotAskedAgain() {
        var guest = new Guest();
        guest.enough = 3;
        try (var fake = new FakeHeaven(sandbox("running")).fallback(guest)) {
            var job = fake.client().sandboxes().get("s").exec("head -c 3", open());
            assertEquals("stdin_closed", code(() -> job.writeStdin("abcdef")));
            int sent = fake.seen.size();
            assertEquals("stdin_closed", code(() -> job.writeStdin("def")));
            assertEquals("stdin_closed", code(job::closeStdin), "input that did not arrive was closed as if it had");
            assertTrue(job.stdinStatus().closed());
            assertEquals(sent, fake.seen.size());
        }
        // A command without open input takes none.
        try (var fake = new FakeHeaven(sandbox("running"), job("running"), taken(0, true))) {
            var job = fake.client().sandboxes().get("s").exec("sleep 9", new SandboxOptions().wait(false));
            assertEquals("stdin_closed", code(() -> job.writeStdin("a")));
        }
    }

    @Test
    void aClosedAnswerNeverSaysHowMuchArrived() {
        // A command that has ended answers with the offset that it was asked with.
        for (long position : new long[] {0, 1000}) {
            var guest = new Guest();
            guest.got.writeBytes(new byte[500]);
            guest.ended = true;
            try (var fake = new FakeHeaven(sandbox("running")).fallback(guest)) {
                var job = fake.client().sandboxes().get("s").result("j");
                assertEquals("stdin_closed", code(() -> job.writeStdinAt(position, new byte[10])));
                assertEquals(new SandboxStdin(0, true), job.stdinStatus());
                assertEquals("stdin_closed", code(job::closeStdin));
            }
        }
        // It ended after the first part, and the answer to the second looks as if all of it was there.
        try (var fake = new FakeHeaven(sandbox("running"), job("running"), taken(1, false), taken(2, true))) {
            var job = fake.client().sandboxes().get("s").exec("cat", open());
            assertEquals(1, job.writeStdin("a"));
            assertEquals("stdin_closed", code(() -> job.writeStdin("b")));
            assertEquals(new SandboxStdin(1, true), job.stdinStatus());
            // What an earlier answer confirmed stays confirmed.
            assertEquals(1, job.writeStdinAt(0, new byte[] {'a'}));
        }
        // All of it was confirmed, so the end of the command loses nothing.
        try (var fake = new FakeHeaven(sandbox("running"), job("running"), taken(1, false), taken(1, true))) {
            var job = fake.client().sandboxes().get("s").exec("cat", open());
            job.writeStdin("a");
            job.closeStdin();
            job.closeStdin();
            assertEquals(4, fake.seen.size());
        }
    }

    /** The ways to come by a command that may have run before. */
    private static List<Function<Sandbox, SandboxJob>> again() {
        return List.of(box -> box.result("j"), box -> box.exec("cat", open().idempotencyKey("j")),
                box -> box.api.attach(new SandboxJobReference("s", "j")));
    }

    @Test
    void aCommandFromBeforeAsksWhereItsInputGoesOn() {
        for (var find : again()) {
            var guest = new Guest();
            guest.got.writeBytes(new byte[] {'a', 'b'});
            try (var fake = new FakeHeaven(sandbox("running")).fallback(r -> r.path().equals("/v2/sandboxes/s") ? sandbox("running") : guest.apply(r))) {
                var job = find.apply(fake.client().sandboxes().get("s"));
                var e = assertThrows(HeavenException.class, () -> job.writeStdin("c"));
                assertEquals(List.of("stdin_offset", "j"), List.of(e.code(), e.job()));
                assertTrue(e.getMessage().startsWith("The command has 2 bytes"), e.getMessage());
                assertEquals("stdin_offset", code(job::closeStdin));
                assertEquals(new SandboxStdin(2, false), job.stdinStatus());
                assertEquals("stdin_offset", code(() -> job.writeStdin("c")), "asking how much there is settled it");
                assertEquals("stdin_offset", code(() -> job.writeStdinAt(3, new byte[] {'c'})), "it left a gap");
                assertThrows(IllegalArgumentException.class, () -> job.writeStdinAt(-1, new byte[] {'c'}));
                assertTrue(inputs(fake).stream().allMatch(r -> r.json().get("data").equals("") && r.json().get("end").equals(false)));
                assertEquals(3, job.writeStdinAt(2, new byte[] {'c'}));
                assertEquals(4, job.writeStdin("d"));
                job.closeStdin();
                assertEquals("abcd", guest.got.toString(StandardCharsets.UTF_8));
                assertTrue(guest.closed);
            }
        }
    }

    @Test
    void aCommandFromBeforeWithoutInputStartsAtZero() {
        for (var find : again()) {
            var guest = new Guest();
            try (var fake = new FakeHeaven(sandbox("running")).fallback(r -> r.path().equals("/v2/sandboxes/s") ? sandbox("running") : guest.apply(r))) {
                assertEquals(1, find.apply(fake.client().sandboxes().get("s")).writeStdin("a"));
                assertEquals(List.of(fields("offset", 0, "data", "", "end", false), fields("offset", 0, "data", "YQ==", "end", false)),
                        inputs(fake).stream().map(Seen::json).toList());
            }
        }
    }

    @Test
    void theSameInputCanBeWrittenAgainFromTheStart() {
        var guest = new Guest();
        guest.got.writeBytes(new byte[] {'a', 'b', 'c'});
        try (var fake = new FakeHeaven(sandbox("running")).fallback(guest)) {
            var job = fake.client().sandboxes().get("s").result("j");
            assertEquals(3, job.writeStdinAt(0, new byte[] {'a', 'b'}));
            var e = assertThrows(HeavenException.class, job::closeStdin);
            assertEquals("stdin_offset", e.code());
            assertTrue(e.getMessage().contains("up to 2"), e.getMessage());
            assertEquals(5, job.writeStdin("cde"));
            job.closeStdin();
            assertEquals("abcde", guest.got.toString(StandardCharsets.UTF_8));
            // Only what the command did not have was sent.
            assertEquals(List.of("", "ZGU=", ""), inputs(fake).stream().map(r -> r.json().get("data")).toList());
        }
        // It had all of it, and only the end is missing.
        guest.got.reset();
        guest.got.writeBytes(new byte[] {'a'});
        guest.closed = false;
        try (var fake = new FakeHeaven(sandbox("running")).fallback(guest)) {
            var job = fake.client().sandboxes().get("s").result("j");
            job.writeStdinAt(job.stdinStatus().offset(), new byte[0]);
            job.closeStdin();
            assertTrue(guest.closed);
        }
    }

    @Test
    void theEndIsAskedForUntilHeavenConfirmsIt() {
        var guest = new Guest();
        guest.busy = 5;
        try (var fake = new FakeHeaven(sandbox("running")).fallback(guest)) {
            var job = fake.client().sandboxes().get("s").exec("cat", open());
            job.writeStdin("a");
            job.closeStdin();
            assertTrue(guest.closed);
            assertEquals(0.25 + 0.5 + 1 + 2 + 2, fake.now, 0.001, "it did not wait longer each time");
        }
        var never = new Guest();
        never.busy = Integer.MAX_VALUE;
        try (var fake = new FakeHeaven(sandbox("running")).fallback(never)) {
            var job = fake.client().sandboxes().get("s").exec("cat", open());
            job.writeStdin("a");
            var late = assertThrows(SandboxTimeoutException.class, () -> job.closeStdin(Duration.ofSeconds(3)));
            assertEquals("j", late.job());
            assertEquals(3, fake.now, 0.001);
            assertEquals("stdin_closed", code(() -> job.writeStdin("b")), "the end can still come, and cut this off");
            assertThrows(SandboxTimeoutException.class, job::closeStdin);
            assertEquals(303, fake.now, 0.001);
            never.busy = 0;
            job.closeStdin();
            assertEquals("a", never.got.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void whatSomethingElseWroteIsNotTakenForThisInput() {
        var guest = new Guest();
        try (var fake = new FakeHeaven(sandbox("running")).fallback(guest)) {
            var job = fake.client().sandboxes().get("s").exec("cat", open());
            assertEquals(1, job.writeStdin("a"));
            guest.got.writeBytes(new byte[] {'x', 'y', 'z'});
            assertEquals("stdin_conflict", code(() -> job.writeStdin("b")));
            assertEquals("stdin_offset", code(() -> job.writeStdin("b")));
            assertEquals("stdin_conflict", code(job::closeStdin));
            assertEquals(5, job.writeStdinAt(job.stdinStatus().offset(), new byte[] {'b'}));
            assertEquals("axyzb", guest.got.toString(StandardCharsets.UTF_8));
            // It can also show while nothing is written.
            guest.got.writeBytes(new byte[] {'!'});
            assertEquals(6, job.writeStdin(""));
            assertEquals("stdin_offset", code(() -> job.writeStdin("c")));
        }
    }

    @Test
    void aCommandThatWasCancelledForItsInputSaysSoWhateverItsExitCode() {
        for (int status : new int[] {143, 0}) {
            try (var fake = new FakeHeaven(sandbox("running"), job("running"),
                    job("cancelled", "exit_code", status, "stderr", "Heaven cancelled the command because its input stopped arriving.\n"))) {
                var ended = fake.client().sandboxes().get("s").exec("cat", open().stdinTimeoutSeconds(1)).waitFor();
                assertEquals(List.of("cancelled", status), List.of(ended.state(), ended.exitCode()));
                assertTrue(ended.stderr().contains("input stopped arriving"));
            }
        }
    }

    @Test
    void writesFromManyThreadsArriveWholeAndOneAtATime() throws Exception {
        var guest = new Guest();
        guest.room = 7;
        try (var fake = new FakeHeaven(sandbox("running")).fallback(guest)) {
            var job = fake.client().sandboxes().get("s").exec("cat", open());
            var threads = new ArrayList<Thread>();
            for (int i = 0; i < 6; i++) {
                String line = String.valueOf((char) ('a' + i)).repeat(20) + "\n";
                threads.add(new Thread(() -> {
                    for (int n = 0; n < 3; n++) job.writeStdin(line);
                }));
            }
            for (var t : threads) t.start();
            for (var t : threads) t.join();
            var lines = guest.got.toString(StandardCharsets.UTF_8).split("\n");
            assertEquals(18, lines.length);
            for (var line : lines) assertEquals(String.valueOf(line.charAt(0)).repeat(20), line);
            assertEquals(1, guest.most.get(), "two writes went at once");
        }
    }

    @Test
    void aRefusalKeepsWhatItSaysAndNothingRunsInItsPlace() {
        // A sandbox from before open input.
        try (var fake = new FakeHeaven(sandbox("running"), refusal(409, "sandbox_outdated"))) {
            var box = fake.client().sandboxes().get("s");
            assertEquals("sandbox_outdated", assertThrows(HeavenException.class, () -> box.exec("cat", open())).code());
            assertEquals(2, fake.seen.size());
        }
        // A Heaven from before it.
        try (var fake = new FakeHeaven(sandbox("running"), refusal(400, "invalid_request", "field", "stdin_open"))) {
            var box = fake.client().sandboxes().get("s");
            var e = assertThrows(HeavenException.class, () -> box.exec("cat", open()));
            assertEquals(List.of("invalid_request", "stdin_open"), List.of(e.code(), e.field()));
            assertEquals(2, fake.seen.size());
        }
        // The part before is still on its way, then the sandbox is paused.
        try (var fake = new FakeHeaven(sandbox("running"), job("running"), refusal(409, "sandbox_busy", "retry_after_seconds", 1),
                refusal(409, "wrong_state", "state", "paused"), taken(1, false))) {
            var job = fake.client().sandboxes().get("s").exec("cat", open());
            var e = assertThrows(HeavenException.class, () -> job.writeStdin("a"));
            assertEquals(List.of("wrong_state", "paused", "j"), List.of(e.code(), e.state(), e.job()));
            assertEquals(1, job.writeStdin("a"));
            assertEquals(1, inputs(fake).stream().map(Seen::json).distinct().count(), "a repeat was not the same request");
        }
        // An answer without the offset is no answer.
        try (var fake = new FakeHeaven(sandbox("running"), job("running"), json(200, Map.of("closed", false)))) {
            assertEquals("no_answer", code(() -> fake.client().sandboxes().get("s").exec("cat", open()).writeStdin("a")));
        }
    }

    @Test
    void openInputNeedsACommandThatIsNotWaitedFor() {
        try (var fake = new FakeHeaven(sandbox("running"))) {
            var box = fake.client().sandboxes().get("s");
            for (var wrong : List.of(new SandboxOptions().stdinOpen(true), new SandboxOptions().stdinTimeoutSeconds(5),
                    open().onStdout(System.out::print),
                    // Input comes with the command or while it runs, never both.
                    open().stdin("first"), open().stdin(""), open().stdin(new byte[] {1}))) {
                assertThrows(IllegalArgumentException.class, () -> box.exec("cat", wrong));
            }
            assertThrows(IllegalArgumentException.class, () -> box.stop(open()));
            assertThrows(IllegalArgumentException.class, () -> fake.client().sandboxes().create(open()));
            assertEquals(1, fake.seen.size());
        }
    }
}
