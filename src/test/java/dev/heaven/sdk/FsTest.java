package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** The file system of a sandbox, and results that come in pages. */
class FsTest {
    private static final String KEY = "k";
    private static final Reply DONE = json(200, Map.of("sandbox", "s"));

    private static SandboxOptions options() {
        return new SandboxOptions();
    }

    private static Reply entries(String next, String... paths) {
        var entries = List.of(paths).stream().map(p -> fields("path", p, "kind", "file", "size", 5_000_000_000L)).toList();
        return json(200, next == null ? fields("sandbox", "s", "entries", entries) : fields("sandbox", "s", "entries", entries, "next", next));
    }

    private record Change(Consumer<SandboxFs> send, Map<String, Object> body) {}

    @Test
    void eachChangeSendsItsOwnFieldsAndIsSentAgainWithTheSameKey() {
        for (var c : List.of(
                new Change(fs -> fs.mkdir("/work/a"), Map.of("op", "mkdir", "path", "/work/a")),
                new Change(fs -> fs.mkdir("/work/a/b", options().parents(true)), Map.of("op", "mkdir", "path", "/work/a/b", "parents", true)),
                new Change(fs -> fs.remove("/work/a"), Map.of("op", "remove", "path", "/work/a")),
                new Change(fs -> fs.rename("/work/a", "/work/b"), Map.of("op", "rename", "path", "/work/a", "to", "/work/b")),
                new Change(fs -> fs.edit("/work/a", "old", ""), Map.of("op", "edit", "path", "/work/a", "old_text", "old", "new_text", "")),
                new Change(fs -> fs.edit("/work/a", "old", "new", options().expectedSha256("ab")),
                        Map.of("op", "edit", "path", "/work/a", "old_text", "old", "new_text", "new", "expected_sha256", "ab")))) {
            try (var fake = new FakeHeaven(sandbox("running"), DROP, json(200, Map.of("sandbox", "s", "sha256", "cd".repeat(32))))) {
                c.send.accept(fake.client().sandboxes().get("s").fs());
                var sent = fake.seen.subList(1, 3);
                for (var r : sent) assertEquals(List.of("POST /v2/sandboxes/s/fs", c.body), List.of(r.line(), r.json()));
                assertNotNull(sent.get(0).key());
                assertEquals(sent.get(0).key(), sent.get(1).key());
            }
        }
    }

    @Test
    void aLostChangeSaysHowToFindOutAndALostReadSaysToReadAgain() {
        try (var fake = new FakeHeaven(sandbox("running")).fallback(r -> DROP)) {
            var fs = fake.client(0).sandboxes().get("s").fs();
            for (Consumer<SandboxOptions> change : List.<Consumer<SandboxOptions>>of(o -> fs.mkdir("/a", o), o -> fs.remove("/a", o),
                    o -> fs.rename("/a", "/b", o), o -> fs.edit("/a", "b", "c", o))) {
                var e = assertThrows(HeavenException.class, () -> change.accept(options().idempotencyKey(KEY)));
                assertEquals(List.of("no_answer", KEY, KEY), List.of(e.code(), e.idempotencyKey(), fake.last().key()));
                assertTrue(e.getMessage().contains("may or may not"), e.getMessage());
            }
            var e = assertThrows(HeavenException.class, () -> fs.stat("/a"));
            assertNull(e.idempotencyKey());
            assertFalse(e.getMessage().contains("change"), e.getMessage());
        }
    }

    @Test
    void readsAnswerWhatIsThereAndNeverGuess() {
        try (var fake = new FakeHeaven(sandbox("running"),
                json(200, fields("sandbox", "s", "entry", fields("path", "/work", "kind", "directory", "size", 4096))),
                json(200, fields("sandbox", "s", "exists", true)), json(200, fields("sandbox", "s", "exists", false)), DONE, DONE, DONE,
                refusal(404, "not_found", "later_field", "kept"))) {
            var fs = fake.client().sandboxes().get("s").fs();
            assertEquals(new SandboxEntry("/work", "directory", 4096), fs.stat("/work"));
            assertEquals(Map.of("op", "stat", "path", "/work"), fake.last().json());
            assertTrue(fs.exists("/work"));
            assertFalse(fs.exists("/gone"));
            assertEquals(Map.of("op", "exists", "path", "/gone"), fake.last().json());
            assertEquals("no_answer", assertThrows(HeavenException.class, () -> fs.exists("/a")).code());
            assertEquals("no_answer", assertThrows(HeavenException.class, () -> fs.stat("/a")).code());
            assertEquals("no_answer", assertThrows(HeavenException.class, () -> fs.list("/a").toList()).code());
            // A refusal is not a "no" either, and keeps what the SDK does not know.
            var e = assertThrows(HeavenException.class, () -> fs.exists("/a"));
            assertEquals(List.of("not_found", "kept"), List.of(e.code(), e.details().get("later_field")));
        }
    }

    @Test
    void aLoopReadsAPageOnlyWhenItGetsThere() {
        try (var fake = new FakeHeaven(sandbox("running"), entries("c1", "/a", "/b"), entries("c2"), entries(null, "/c"), entries("c1", "/a", "/b"))) {
            var fs = fake.client().sandboxes().get("s").fs();
            var found = fs.search("/work", "*.log");
            assertEquals(1, fake.seen.size(), "it read before the loop");
            assertEquals(List.of("/a", "/b", "/c").stream().map(path -> new SandboxEntry(path, "file", 5_000_000_000L)).toList(), found.toList());
            assertEquals(List.of(fields("query", "*.log", "limit", 200, "op", "search", "path", "/work"),
                    fields("query", "*.log", "cursor", "c1", "limit", 200, "op", "search", "path", "/work"),
                    fields("query", "*.log", "cursor", "c2", "limit", 200, "op", "search", "path", "/work")),
                    fake.seen.subList(1, 4).stream().map(Seen::json).toList());
            for (var entry : fs.list("/work")) {
                assertEquals("/a", entry.path());
                break;
            }
            assertEquals(5, fake.seen.size(), "it read a page that nobody asked for");
            assertEquals(Map.of("op", "list", "path", "/work", "limit", 200), fake.last().json());
        }
    }

    @Test
    void anEmptyPageIsNotTheEndOfAFolder() {
        try (var fake = new FakeHeaven(sandbox("running"), entries("c1"), entries("c2"), entries(null, "/a"))) {
            var found = fake.client().sandboxes().get("s").fs().list("/work").toList();
            assertEquals(List.of(new SandboxEntry("/a", "file", 5_000_000_000L)), found);
            assertEquals(List.of(fields("limit", 200, "op", "list", "path", "/work"),
                    fields("cursor", "c1", "limit", 200, "op", "list", "path", "/work"),
                    fields("cursor", "c2", "limit", 200, "op", "list", "path", "/work")),
                    fake.seen.subList(1, 4).stream().map(Seen::json).toList());
        }
    }

    @Test
    void aListGoesOnWithEitherCursorAndEndsWithoutOne() {
        var entry = List.of(fields("path", "/a", "kind", "file", "size", 1));
        // Heaven now, then one from before next_cursor, then one page that has it as null beside next.
        try (var fake = new FakeHeaven(sandbox("running"), json(200, fields("sandbox", "s", "entries", entry, "next", "c1", "next_cursor", "c1")),
                json(200, fields("sandbox", "s", "entries", List.of(), "next", "c2")),
                json(200, fields("sandbox", "s", "entries", entry, "next", "c3", "next_cursor", null)),
                json(200, fields("sandbox", "s", "entries", entry, "next_cursor", null)))) {
            assertEquals(3, fake.client().sandboxes().get("s").fs().list("/work").toList().size());
            assertEquals(Arrays.asList(null, "c1", "c2", "c3"), fake.seen.subList(1, 5).stream().map(r -> r.json().get("cursor")).toList());
        }
    }

    @Test
    void aCursorThatComesBackIsAnErrorAndNoEndlessLoop() {
        try (var fake = new FakeHeaven(sandbox("running"), entries("c1", "/a"), entries("c2")).fallback(r -> entries("c1"))) {
            var found = fake.client().sandboxes().get("s").fs().list("/work").iterator();
            assertEquals("/a", found.next().path());
            assertEquals("no_answer", assertThrows(HeavenException.class, found::hasNext).code());
            assertEquals(4, fake.seen.size());
        }
    }

    @Test
    void anEditAnswersTheDigestAndOneInDoubtIsNotSentAgain() {
        try (var fake = new FakeHeaven(sandbox("running"), json(200, Map.of("sandbox", "s", "sha256", "cd".repeat(32))), refusal(409, "outcome_unknown"),
                refusal(404, "path_not_found", "field", "path"), DONE, json(200, Map.of("sandbox", "s", "sha256", "")),
                json(200, Map.of("sandbox", "s", "sha256", "CD".repeat(32))), json(200, Map.of("sha256", "cd".repeat(32))))) {
            var fs = fake.client().sandboxes().get("s").fs();
            assertEquals("cd".repeat(32), fs.edit("a", "x", "y"));
            var e = assertThrows(HeavenException.class, () -> fs.edit("a", "x", "y", options().idempotencyKey(KEY)));
            assertEquals(List.of("outcome_unknown", KEY), List.of(e.code(), e.idempotencyKey()));
            assertEquals(3, fake.seen.size(), "it sent the change again");
            e = assertThrows(HeavenException.class, () -> fs.stat("a"));
            assertEquals(List.of("path_not_found", "path"), List.of(e.code(), e.field()));
            // Without the digest, the next edit could not notice that someone else changed the file.
            for (int i = 0; i < 4; i++) {
                e = assertThrows(HeavenException.class, () -> fs.edit("a", "x", "y", options().idempotencyKey(KEY)));
                assertEquals(List.of("no_answer", KEY, true), List.of(e.code(), e.idempotencyKey(), e.outcomeUnknown()));
                assertTrue(e.getMessage().contains("the digest of the new content. The change may or may not"), e.getMessage());
            }
            int sent = fake.seen.size();
            for (String none : new String[] {null, ""}) assertThrows(IllegalArgumentException.class, () -> options().expectedSha256(none));
            assertEquals(sent, fake.seen.size());
        }
    }

    @Test
    void aLoopGoesOnFromThePageThatFailed() {
        try (var fake = new FakeHeaven(
                json(200, fields("sandboxes", List.of(sandbox("running", "sandbox", "a").parsed()), "next_cursor", "more")),
                refusal(500, "internal"),
                json(200, fields("sandboxes", List.of(sandbox("paused", "sandbox", "b").parsed()), "next_cursor", null)))) {
            var boxes = fake.client().sandboxes().iterate(List.of("running", "paused"), Map.of("team", "web")).iterator();
            assertEquals("a", boxes.next().id());
            assertEquals("internal", assertThrows(HeavenException.class, boxes::hasNext).code());
            assertEquals("b", boxes.next().id());
            assertFalse(boxes.hasNext());
            assertThrows(NoSuchElementException.class, boxes::next);
            assertEquals(List.of("more", "more"), fake.seen.subList(1, 3).stream().map(r -> r.one("cursor")).toList());
            assertTrue(fake.seen.stream().allMatch(r -> "running,paused".equals(r.one("state")) && "team:web".equals(r.one("label"))));
        }
    }

    @Test
    void whatCannotWorkIsRefusedBeforeAnythingIsSent() {
        try (var fake = new FakeHeaven(sandbox("running"))) {
            var box = fake.client().sandboxes().get("s");
            assertThrows(IllegalArgumentException.class, () -> box.fs().edit("/a", "", "x"));
            assertThrows(IllegalArgumentException.class, () -> box.fs().remove("/a", options().parents(true)));
            assertThrows(IllegalArgumentException.class, () -> box.fs().mkdir("/a", options().expectedSha256("ab")));
            assertThrows(IllegalArgumentException.class, () -> box.exec("true", options().parents(true)));
            assertThrows(IllegalArgumentException.class, () -> box.fork(options().expectedSha256("ab")));
            assertEquals(1, fake.seen.size());
        }
    }
}
