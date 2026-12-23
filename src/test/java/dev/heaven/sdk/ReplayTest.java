package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A create or fork with a key of the caller's can answer the sandbox of an earlier request, with work in it. */
@Timeout(60)
class ReplayTest {
    private static final String KEY = "mine";
    private static final List<String> FIRST = List.of("queued", "starting");
    private static final List<String> USED_AND_WAITING = List.of("pausing", "stopping", "deleting");
    /** Heaven can add states, and this SDK does not know what they mean. */
    private static final List<String> USED_AND_ENDED = List.of("paused", "stopped", "archived");

    private record Way(String name, BiFunction<Sandbox, SandboxOptions, Sandbox> send) {}

    private static final List<Way> WAYS = List.of(new Way("create", (source, o) -> source.api.create(o)), new Way("fork", Sandbox::fork));
    private static final Way SHARED = new Way("getOrCreate", (source, o) -> source.api.getOrCreate("web", o).sandbox());

    /** How a wait ends without the sandbox running. */
    private enum End {
        TIMEOUT("timeout"), REFUSAL("permission_missing"), OUTAGE("no_answer"), NO_STATE("no_answer"), INTERRUPT("interrupted"),
        INTERRUPTED_CREATE("interrupted"), BUG(null);

        final String code;

        End(String code) { this.code = code; }

        Duration timeout() { return this == TIMEOUT ? Duration.ofSeconds(3) : Duration.ofHours(1); }

        Reply poll(Thread caller, Reply same) {
            return switch (this) {
                case REFUSAL -> refusal(403, "permission_missing");
                case OUTAGE -> raw(521, "error code: 521", "text/plain");
                case NO_STATE -> json(200, Map.of("sandbox", "new", "run", "r"));
                case INTERRUPT -> {
                    caller.interrupt();
                    yield same;
                }
                default -> same;
            };
        }
    }

    private static Reply made(String state) {
        return sandbox(state, "sandbox", "new", "run", "r");
    }

    /**
     * What a create or fork throws when Heaven answers it with the first of
     * {@code states}, each read with the next one, and then {@code end} comes.
     */
    private static RuntimeException failed(FakeHeaven fake, Way way, String key, End end, String... states) {
        var caller = Thread.currentThread();
        fake.fallback(r -> {
            if (r.method().equals("DELETE")) return DELETED;
            if (r.path().equals("/v2/sandboxes/web")) return refusal(404, "not_found");
            if (r.path().equals("/v2/sandboxes/source")) return sandbox("stopped", "sandbox", "source", "run", "old");
            if (r.method().equals("POST")) {
                if (end == End.INTERRUPTED_CREATE) caller.interrupt();
                return made(states[0]);
            }
            int reads = (int) fake.lines().stream().filter(l -> l.startsWith("GET /v2/runs/r")).count();
            return reads < states.length ? made(states[reads]) : end.poll(caller, made(states[states.length - 1]));
        });
        var client = fake.client();
        if (end == End.BUG) {
            var clock = client.clock;
            client.clock = new Heaven.Clock() {
                @Override
                public long nanos() { return clock.nanos(); }

                @Override
                public void sleep(Duration d) { throw new IllegalStateException("a bug"); }
            };
        }
        var source = client.sandboxes().get("source");
        try {
            var e = assertThrows(RuntimeException.class, () -> way.send.apply(source, new SandboxOptions().idempotencyKey(key).timeout(end.timeout())));
            assertEquals(end == End.INTERRUPT || end == End.INTERRUPTED_CREATE, Thread.currentThread().isInterrupted(), "the interrupt was lost or made up");
            return e;
        } finally {
            Thread.interrupted();
        }
    }

    private static List<String> deletes(FakeHeaven fake) {
        return fake.lines().stream().filter(l -> l.startsWith("DELETE")).toList();
    }

    /** Nothing was deleted, and the error has the sandbox and says that it is still there. */
    private static void kept(Way way, String key, End end, String... states) {
        String what = way.name + " " + end + " " + List.of(states);
        try (var fake = new FakeHeaven()) {
            var e = failed(fake, way, key, end, states);
            assertEquals(List.of(), deletes(fake), what + " deleted a sandbox that can have work in it");
            assertEquals(1, fake.seen.stream().filter(r -> r.method().equals("POST")).count(), what);
            if (end == End.BUG) {
                assertEquals("a bug", e.getMessage(), what);
                return;
            }
            var error = assertInstanceOf(HeavenException.class, e, what);
            assertEquals(end.code, error.code(), what);
            assertEquals("new", error.sandbox().id(), what);
            assertEquals("r", error.run(), what);
            assertTrue(error.getMessage().contains("Sandbox new was not deleted"), what + ": " + error.getMessage());
        }
    }

    @Test
    void aRepeatThatFindsAUsedSandboxNeverDeletesIt() {
        for (var way : WAYS) {
            for (String state : USED_AND_WAITING) {
                for (var end : End.values()) kept(way, KEY, end, state);
            }
            for (String state : USED_AND_ENDED) {
                try (var fake = new FakeHeaven()) {
                    var e = assertInstanceOf(SandboxFailedException.class, failed(fake, way, KEY, End.TIMEOUT, state));
                    assertEquals(List.of(state, "new", List.of()), List.of(e.state(), e.sandbox().id(), deletes(fake)));
                }
            }
        }
    }

    @Test
    void aSandboxThatIsSeenInUseDuringTheWaitIsKept() {
        for (var way : WAYS) {
            for (String first : FIRST) {
                for (String state : USED_AND_WAITING) {
                    for (var end : End.values()) {
                        // An interrupt during the create ends the wait before another state is seen.
                        if (end != End.INTERRUPTED_CREATE) kept(way, KEY, end, first, state);
                    }
                }
                for (String state : USED_AND_ENDED) {
                    try (var fake = new FakeHeaven()) {
                        var e = assertInstanceOf(SandboxFailedException.class, failed(fake, way, KEY, End.TIMEOUT, first, state));
                        assertEquals(List.of(state, "new", List.of()), List.of(e.state(), e.sandbox().id(), deletes(fake)), way.name + " " + first);
                    }
                }
                // An answer without a state rules nothing out.
                kept(way, KEY, End.NO_STATE, first);
            }
        }
    }

    @Test
    void aFirstStartThatNobodyGotIsStillDeletedOnce() {
        for (var way : WAYS) {
            for (String key : Arrays.asList(KEY, null)) {
                for (String first : FIRST) {
                    for (var end : End.values()) {
                        if (key != null && end == End.NO_STATE) continue;
                        String what = way.name + " " + key + " " + first + " " + end;
                        try (var fake = new FakeHeaven()) {
                            var e = failed(fake, way, key, end, first);
                            assertEquals(List.of("DELETE /v2/sandboxes/new"), deletes(fake), what);
                            assertNotEquals(KEY, fake.last().key(), what);
                            if (end.code != null) assertEquals(end.code, ((HeavenException) e).code(), what);
                            if (end == End.TIMEOUT) assertTrue(e.getMessage().contains("so it was deleted"), e.getMessage());
                        }
                    }
                }
            }
            // Without a key of the caller's, this request made the sandbox and nobody else has it.
            for (String state : USED_AND_ENDED) {
                try (var fake = new FakeHeaven()) {
                    assertInstanceOf(SandboxFailedException.class, failed(fake, way, null, End.TIMEOUT, "starting", state));
                    assertEquals(List.of("DELETE /v2/sandboxes/new"), deletes(fake), way.name + " " + state);
                }
            }
        }
    }

    @Test
    void aRepeatThatIsAnsweredWithAnotherRunOrSandboxDeletesNothing() {
        var others = List.of(sandbox("starting", "sandbox", "new", "run", "r2"), sandbox("queued", "sandbox", "other", "run", "r"),
                sandbox("queued", "sandbox", "new", "run", null));
        for (var way : WAYS) {
            for (var other : others) {
                for (boolean back : List.of(false, true)) {
                    for (String key : Arrays.asList(KEY, null)) {
                        String what = way.name + " " + key + " " + back + " " + others.indexOf(other);
                        try (var fake = new FakeHeaven()) {
                            fake.fallback(r -> {
                                if (r.method().equals("DELETE")) return DELETED;
                                if (r.path().equals("/v2/sandboxes/source")) return sandbox("stopped", "sandbox", "source", "run", "old");
                                if (r.method().equals("POST")) return made("queued");
                                long reads = fake.lines().stream().filter(l -> l.startsWith("GET /v2/runs/r")).count();
                                return back && reads > 1 ? made("queued") : other;
                            });
                            var source = fake.client().sandboxes().get("source");
                            var options = new SandboxOptions().idempotencyKey(key).timeout(Duration.ofSeconds(3));
                            assertThrows(SandboxTimeoutException.class, () -> way.send.apply(source, options), what);
                            // Without a key of the caller's, it can only be what this call made.
                            assertEquals(key == null ? List.of("DELETE /v2/sandboxes/new") : List.of(), deletes(fake), what);
                        }
                    }
                }
            }
        }
    }

    @Test
    void nothingIsDeletedThatIsGoneOrThatRuns() {
        for (var way : WAYS) {
            for (String key : Arrays.asList(KEY, null)) {
                for (String state : List.of("deleted", "failed")) {
                    try (var fake = new FakeHeaven()) {
                        assertEquals(state, assertInstanceOf(SandboxFailedException.class, failed(fake, way, key, End.TIMEOUT, "queued", state)).state());
                        assertEquals(List.of(), deletes(fake));
                    }
                }
            }
            try (var fake = new FakeHeaven(sandbox("stopped"), made("running"))) {
                var source = fake.client().sandboxes().get("source");
                assertEquals("running", way.send.apply(source, new SandboxOptions().idempotencyKey(KEY)).state());
                assertEquals(2, fake.seen.size());
            }
        }
    }

    @Test
    void getOrCreateDeletesNothingWhateverItsWaitEndsWith() {
        for (String key : Arrays.asList(KEY, null)) {
            for (var end : End.values()) {
                for (String first : FIRST) kept(SHARED, key, end, first);
                for (String state : USED_AND_WAITING) kept(SHARED, key, end, state);
            }
        }
    }

    /** Heaven names the run that a create or fork began. An answer without it does not say what was made, whoever chose the key. */
    @Test
    void aStartWithoutARunToWaitForIsUnknownAndDeletesNothing() {
        for (var way : List.of(WAYS.get(0), WAYS.get(1), SHARED)) {
            for (String key : Arrays.asList(KEY, null)) {
                for (String state : FIRST) {
                    for (boolean interrupted : List.of(false, true)) {
                        String what = way.name + " " + key + " " + state + " " + interrupted;
                        var caller = Thread.currentThread();
                        try (var fake = new FakeHeaven()) {
                            fake.fallback(r -> {
                                if (r.method().equals("DELETE")) return DELETED;
                                if (r.path().equals("/v2/sandboxes/web")) return refusal(404, "not_found");
                                if (r.method().equals("GET")) return sandbox("stopped");
                                if (interrupted) caller.interrupt();
                                return sandbox(state, "sandbox", "new", "run", null);
                            });
                            var source = fake.client().sandboxes().get("source");
                            HeavenException e;
                            try {
                                e = assertThrows(HeavenException.class, () -> way.send.apply(source, new SandboxOptions().idempotencyKey(key)), what);
                                assertEquals(interrupted, Thread.currentThread().isInterrupted(), what);
                            } finally {
                                Thread.interrupted();
                            }
                            var changes = fake.seen.stream().filter(r -> !r.method().equals("GET")).toList();
                            assertEquals(1, changes.size(), what + " " + fake.lines());
                            assertEquals(List.of("no_answer", true, "new", changes.get(0).key()),
                                    Arrays.asList(e.code(), e.outcomeUnknown(), e.sandbox() == null ? null : e.sandbox().id(), e.idempotencyKey()), what);
                            if (key != null) assertEquals(key, e.idempotencyKey(), what);
                            assertTrue(e.getMessage().contains("with idempotency key " + e.idempotencyKey() + " to find out"), e.getMessage());
                            // Without a wait, its ID is all it takes.
                            if (!interrupted) assertEquals("new", way.send.apply(source, new SandboxOptions().idempotencyKey(key).wait(false)).id());
                        }
                    }
                }
            }
        }
    }
}
