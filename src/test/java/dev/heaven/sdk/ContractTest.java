package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The public calls against the examples that heaven-sdkgen writes beside
 * every SDK: what goes out for them, and what comes back from their answers.
 */
@Timeout(20)
class ContractTest {
    private static final Map<String, Object> FIXTURE = fixture();
    /** What a newer Heaven could add to an answer. */
    private static final Map<String, Object> FUTURE = Map.of("from_the_future", Map.of("a", List.of(1)));
    /** Operations without a public method. A new one fails the test until it is here or in {@link #CALLS}. */
    private static final Set<String> UNUSED = Set.of("templates", "feedback");
    /** Here the SDK waits with reads of the run, so its own request asks Heaven to hold nothing. */
    private static final Set<String> NOT_HELD = Set.of("status", "create", "stop", "resume");

    /** One request, with what a caller gives and what Heaven answers. */
    private record Example(String operation, String name, Map<String, Object> ids, Map<String, Object> fields, Map<String, Object> request,
            int status, Map<String, Object> answer, byte[] raw, String key) {
        /** The same example with an idempotency key of the caller's. */
        Example with(String key) { return new Example(operation, name, ids, fields, request, status, answer, raw, key); }

        /** Options with only the key. */
        SandboxOptions keyed() { return new SandboxOptions().idempotencyKey(key); }

        String id(String name) { return Fields.str(ids, name); }

        String text(String name) { return Fields.str(fields, name); }

        /** The bytes in a field in base64, or null. */
        byte[] bytes(String name) { return fields.get(name) == null ? null : decode(fields.get(name)); }

        Reply reply() {
            return raw != null ? new Reply(status, raw, Map.of(), false, false) : json(status, answer);
        }

        @Override
        public String toString() { return operation + ", " + name; }
    }

    private interface PublicCall {
        Object of(Sandbox box, Example e);
    }

    private static final Map<String, PublicCall> CALLS = Map.ofEntries(
            Map.entry("project_info", (box, e) -> box.api.project()),
            Map.entry("list", (box, e) -> page(e, box.api.iterate(e.text("state") == null ? null : List.of(e.text("state").split(",")),
                    e.text("label") == null ? null : Map.of(e.text("label").split(":")[0], e.text("label").split(":")[1])))),
            Map.entry("status", (box, e) -> box.api.get(e.id("sandbox"))),
            Map.entry("run", (box, e) -> box.api.getRun(e.id("run"))),
            Map.entry("create", (box, e) -> box.api.create(options(e))),
            Map.entry("snapshot", (box, e) -> box.snapshot(e.text("snapshot"), e.keyed())),
            Map.entry("snapshots", (box, e) -> box.api.snapshots()),
            Map.entry("delete_snapshot", (box, e) -> box.api.deleteSnapshot(e.id("snapshot"), e.keyed())),
            Map.entry("fork", (box, e) -> box.fork(options(e))),
            Map.entry("stop", (box, e) -> box.stop(options(e))),
            Map.entry("start", (box, e) -> box.start(options(e))),
            Map.entry("pause", (box, e) -> box.pause(options(e))),
            Map.entry("resume", (box, e) -> box.resume(options(e))),
            Map.entry("update", (box, e) -> box.update(options(e))),
            Map.entry("cancel", (box, e) -> box.cancel(e.keyed())),
            Map.entry("delete", (box, e) -> box.delete(e.keyed().wait(e.fields.containsKey("wait_seconds")))),
            Map.entry("exec", (box, e) -> box.exec(e.text("command"), options(e).wait(e.fields.containsKey("wait_seconds")))),
            Map.entry("result", (box, e) -> box.result(e.id("job"))),
            Map.entry("logs", (box, e) -> {
                var chunks = new ArrayList<SandboxJob>();
                box.result(e.id("job")).stream(e.text("after"), chunks::add);
                return chunks.get(0);
            }),
            Map.entry("jobs", (box, e) -> page(e, box.jobs().list())),
            Map.entry("cancel_job", (box, e) -> box.result(e.id("job")).cancel(options(e))),
            Map.entry("input", (box, e) -> input(box.result(e.id("job")), e)),
            Map.entry("upload", (box, e) -> box.writeFile(e.text("path"), decode(e.request.get("content")), e.keyed())),
            Map.entry("download", (box, e) -> box.readFile(e.text("path"))),
            Map.entry("transfer", (box, e) -> box.transfer(Fields.map(e.fields, "transfer"), e.text("run"), e.bytes("data"))),
            Map.entry("fs_list", (box, e) -> page(e, box.fs().list(e.text("path")))),
            Map.entry("fs_search", (box, e) -> page(e, box.fs().search(e.text("path"), e.text("query")))),
            Map.entry("fs_stat", (box, e) -> box.fs().stat(e.text("path"))),
            Map.entry("fs_exists", (box, e) -> box.fs().exists(e.text("path"))),
            Map.entry("fs_mkdir", (box, e) -> nothing(() -> box.fs().mkdir(e.text("path"), options(e)))),
            Map.entry("fs_remove", (box, e) -> nothing(() -> box.fs().remove(e.text("path"), e.keyed()))),
            Map.entry("fs_rename", (box, e) -> nothing(() -> box.fs().rename(e.text("path"), e.text("to"), e.keyed()))),
            Map.entry("fs_edit", (box, e) -> box.fs().edit(e.text("path"), e.text("old_text"), e.text("new_text"), options(e))),
            Map.entry("preview", (box, e) -> box.preview(Fields.integerOrNull(e.fields, "port"), e.text("visibility") == null ? "private" : e.text("visibility"),
                    Fields.integerOrNull(e.fields, "expires_in_seconds"), e.keyed())),
            Map.entry("previews", (box, e) -> box.previews()),
            Map.entry("withdraw", (box, e) -> box.withdraw(e.text("name"), Fields.longOrNull(e.fields, "revision"), e.keyed())),
            Map.entry("wallet", (box, e) -> box.api.wallet()),
            Map.entry("storage", (box, e) -> box.storage()));

    /** The option that sends each field. */
    private static final Map<String, BiConsumer<SandboxOptions, Object>> OPTIONS = Map.ofEntries(
            Map.entry("name", (o, v) -> o.name((String) v)),
            Map.entry("size", (o, v) -> o.size((String) v)),
            Map.entry("nested", (o, v) -> o.nested((Boolean) v)),
            Map.entry("stop_after_seconds", (o, v) -> o.stopAfterSeconds(((Number) v).longValue())),
            Map.entry("idle_timeout_seconds", (o, v) -> o.idleTimeoutSeconds(((Number) v).longValue())),
            Map.entry("queue_timeout_seconds", (o, v) -> o.queueTimeoutSeconds(((Number) v).longValue())),
            Map.entry("discard_memory", (o, v) -> o.discardMemory((Boolean) v)),
            Map.entry("labels", (o, v) -> o.labels(strings(v))),
            Map.entry("copy_labels", (o, v) -> o.copyLabels((Boolean) v)),
            Map.entry("budget_micros", (o, v) -> o.budgetMicros(((Number) v).longValue())),
            Map.entry("outbound", (o, v) -> o.outbound((String) v)),
            Map.entry("snapshot", (o, v) -> o.snapshot((String) v)),
            Map.entry("template", (o, v) -> o.template((String) v, (String) v)),
            Map.entry("template_digest", (o, v) -> o.template((String) v, (String) v)),
            Map.entry("cwd", (o, v) -> o.cwd((String) v)),
            Map.entry("env", (o, v) -> o.env(strings(v))),
            Map.entry("stdin", (o, v) -> o.stdin((String) v)),
            Map.entry("encoding", (o, v) -> o.stdin(new byte[] {(byte) 0xff, 0})),
            Map.entry("stdin_open", (o, v) -> o.stdinOpen((Boolean) v)),
            Map.entry("stdin_timeout_seconds", (o, v) -> o.stdinOpen(true).stdinTimeoutSeconds(((Number) v).longValue())),
            Map.entry("execution_timeout_seconds", (o, v) -> o.executionTimeoutSeconds(((Number) v).longValue())),
            Map.entry("force", (o, v) -> o.force((Boolean) v)),
            Map.entry("parents", (o, v) -> o.parents((Boolean) v)),
            Map.entry("expected_sha256", (o, v) -> o.expectedSha256((String) v)));
    /** What the SDK sets itself, or takes as an argument of its own. */
    private static final Set<String> OWN = Set.of("wait_seconds", "source_run", "job", "command", "path", "old_text", "new_text");

    private static SandboxOptions options(Example e) {
        var options = new SandboxOptions().wait(false);
        e.fields.forEach((name, value) -> {
            // Bytes come with their encoding.
            if (!OWN.contains(name) && !(name.equals("stdin") && e.fields.containsKey("encoding"))) OPTIONS.get(name).accept(options, value);
        });
        return options.idempotencyKey(e.key != null ? e.key : e.text("job")); // The key becomes the ID of a command.
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> strings(Object value) {
        return (Map<String, String>) value;
    }

    /** What the pages of a list have their results in. */
    private static String items(Example e) {
        return switch (e.operation) {
            case "list" -> "sandboxes";
            case "jobs" -> "jobs";
            default -> "entries";
        };
    }

    /** The results of the example's page, without a read of the page after it. */
    private static <T> List<T> page(Example e, SandboxPages<T> pages) {
        int size = Fields.list(e.answer, items(e)).size();
        Iterator<T> all = pages.iterator();
        var page = new ArrayList<T>();
        while ((page.isEmpty() || page.size() < size) && all.hasNext()) page.add(all.next());
        return page;
    }

    private static Object nothing(Runnable call) {
        call.run();
        return null;
    }

    private static Object input(SandboxJob job, Example e) {
        byte[] data = e.bytes("data") == null ? new byte[0] : e.bytes("data");
        boolean end = Boolean.TRUE.equals(e.fields.get("end"));
        if (data.length == 0 && !end) return job.stdinStatus();
        try {
            long has = job.writeStdinAt(Fields.longOrNull(e.fields, "offset"), data);
            if (end) job.closeStdin();
            return has;
        } catch (HeavenException closed) {
            return closed.code();
        }
    }

    private static byte[] decode(Object text) {
        return Base64.getDecoder().decode((String) text);
    }

    private static Map<String, Object> fixture() {
        try (var in = ContractTest.class.getResourceAsStream("/contract.json")) {
            return Fields.map(Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Map<String, Object> with(Map<String, Object> map, Map<String, Object> more) {
        var out = new LinkedHashMap<>(map);
        out.putAll(more);
        return out;
    }

    private static List<Example> examples() {
        return Fields.rows(FIXTURE, "cases").stream().map(c -> new Example(Fields.str(c, "operation"), Fields.str(c, "name"), Fields.map(c, "ids"),
                Fields.map(c, "fields"), Fields.map(c, "request"), Fields.integerOrNull(c, "status"), with(Fields.map(c, "answer"), FUTURE),
                c.get("answer_bytes") == null ? null : decode(c.get("answer_bytes")), null)).filter(e -> !UNUSED.contains(e.operation)).toList();
    }

    private static Example example(String operation) {
        return examples().stream().filter(e -> e.operation.equals(operation)).findFirst().orElseThrow();
    }

    /** What is asked before the request of the example, to come by the sandbox, the command or the page. */
    private static List<Reply> before(Example e) {
        var replies = new ArrayList<Reply>();
        replies.add(json(200, with(example("status").answer, fields("sandbox", "sb_example", "run", "run_example", "state", "stopped"))));
        if (Set.of("logs", "cancel_job", "input").contains(e.operation)) replies.add(json(200, example("result").answer));
        if (e.operation.equals("input") && !e.name.startsWith("nothing")) replies.add(taken(Fields.longOrNull(e.fields, "offset"), false));
        String cursor = e.text("cursor");
        if (cursor != null) {
            replies.add(json(200, fields("sandbox", "sb_example", items(e), List.of(), "next_cursor", cursor)));
        }
        return replies;
    }

    private static Reply taken(long offset, boolean closed) {
        return json(200, fields("sandbox", "sb_example", "job", "job_example", "offset", offset, "closed", closed));
    }

    /** The end of what an example began. */
    private static Reply rest(Seen r) {
        if (!r.path().endsWith("/input")) return json(200, fields("sandbox", "sb_example", "entries", List.of()));
        return taken(Fields.longOrNull(r.json(), "offset") + decode(r.json().get("data")).length, Boolean.TRUE.equals(r.json().get("end")));
    }

    /** The request of the example, with what the SDK chooses by itself. */
    private static Map<String, Object> expected(Example e) {
        var query = new LinkedHashMap<>(Fields.map(e.request, "query"));
        var body = e.request.get("body") == null ? null : new LinkedHashMap<>(Fields.map(e.request, "body"));
        if (NOT_HELD.contains(e.operation)) (body == null ? query : body).remove("wait_seconds");
        switch (e.operation) {
            case "list", "jobs" -> query.put("limit", "200");
            case "fs_list", "fs_search" -> body.put("limit", 200);
            case "snapshot", "fork" -> body.put("source_run", "run_example");
            case "preview" -> body.putIfAbsent("visibility", "private");
            case "exec" -> body.remove("job");
            case "input" -> {
                body.putIfAbsent("data", "");
                // The end goes on its own, once the command has everything.
                if (!body.get("data").equals("")) body.put("end", false);
            }
            default -> { }
        }
        return fields("method", e.request.get("method"), "path", e.request.get("path"), "query", query, "body", body, "content", e.request.get("content"));
    }

    private static Map<String, Object> sent(Seen r) {
        var query = new LinkedHashMap<String, Object>();
        r.query().forEach((name, values) -> query.put(name, String.join("&", values)));
        boolean file = "application/octet-stream".equals(r.header("Content-Type"));
        return fields("method", r.method(), "path", r.path(), "query", query, "body", file || r.body().length == 0 ? null : r.json(),
                "content", file ? Base64.getEncoder().encodeToString(r.body()) : null);
    }

    @Test
    void everyOperationHasAPublicCallOrIsKnownToHaveNone() {
        var covered = new TreeSet<>(CALLS.keySet());
        covered.addAll(UNUSED);
        assertEquals(new TreeSet<>(Fields.rows(FIXTURE, "operations").stream().map(o -> Fields.str(o, "operation")).toList()), covered);
        assertTrue(CALLS.keySet().stream().noneMatch(UNUSED::contains));
        for (String operation : CALLS.keySet()) assertNotNull(example(operation));
    }

    @Test
    void publicCallsSendTheRequestsOfTheExamplesAndKeepTheirAnswers() {
        for (var e : examples()) {
            var replies = before(e);
            int at = replies.size();
            replies.add(e.reply());
            try (var fake = new FakeHeaven(replies.toArray(Reply[]::new)).fallback(ContractTest::rest)) {
                var box = fake.client().sandboxes().get("sb_example");
                if (e.fields.containsKey("stdin") && e.fields.containsKey("stdin_open")) {
                    // Heaven takes both, and the SDK refuses them so that one part of the input is never forgotten.
                    assertThrows(IllegalArgumentException.class, () -> CALLS.get(e.operation).of(box, e), e.toString());
                    assertEquals(1, fake.seen.size());
                    continue;
                }
                Object result = CALLS.get(e.operation).of(box, e);
                var r = fake.seen.get(at);
                assertEquals(expected(e), sent(r), e.toString());
                assertEquals(List.of("application/json", "Bearer project-key"), List.of(r.header("Accept"), r.header("Authorization")));
                boolean repeatable = idempotency(e).equals("read") || e.operation.equals("input");
                assertEquals(repeatable, r.key() == null, e + ": " + r.key());
                if (e.fields.containsKey("job")) assertEquals(e.text("job"), r.key());

                var after = fake.seen.subList(at + 1, fake.seen.size()).stream().map(Seen::json).toList();
                assertEquals(switch (e.name) {
                    case "less taken than sent" -> List.of(fields("offset", 4, "data", "AAo=", "end", false), fields("offset", 6, "data", "", "end", true));
                    case "an empty page that is not the last" -> List.of(with(Fields.map(sent(r), "body"), fields("cursor", e.answer.get("next"))));
                    default -> List.of();
                }, after, e.toString());
                same(e, result);
            }
        }
    }

    /** How the contract says that a request can be sent again. */
    private static Object idempotency(Example e) {
        return Fields.rows(FIXTURE, "operations").stream().filter(o -> e.operation.equals(o.get("operation"))).findFirst().orElseThrow().get("idempotency");
    }

    @Test
    void everyChangeWithAKeyTakesTheCallersAndRepeatsTheSameRequest() {
        var covered = new TreeSet<String>();
        for (var plain : examples()) {
            if (!idempotency(plain).equals("key") || plain.fields.containsKey("stdin_open")) continue;
            var e = plain.with("mine");
            covered.add(e.operation);
            var replies = before(e);
            int at = replies.size();
            replies.add(DROP);
            replies.add(e.reply());
            try (var fake = new FakeHeaven(replies.toArray(Reply[]::new))) {
                var box = fake.client(0).sandboxes().get("sb_example");
                var lost = assertThrows(HeavenException.class, () -> CALLS.get(e.operation).of(box, e), e.toString());
                assertEquals(List.of("no_answer", true, "mine"), List.of(lost.code(), lost.outcomeUnknown(), lost.idempotencyKey()), e.toString());
                same(e, CALLS.get(e.operation).of(box, plain.with(lost.idempotencyKey())));
                assertEquals(at + 2, fake.seen.size(), e + " sent something else too");
                var first = fake.seen.get(at);
                var second = fake.seen.get(at + 1);
                assertEquals(List.of(first.line(), first.query(), "mine"), List.of(second.line(), second.query(), second.key()), e.toString());
                assertEquals("mine", first.key(), e.toString());
                assertArrayEquals(first.body(), second.body(), e.toString());
                assertEquals(first.header("Content-Type"), second.header("Content-Type"), e.toString());
            }
        }
        assertEquals(new TreeSet<>(Fields.rows(FIXTURE, "operations").stream().filter(o -> "key".equals(o.get("idempotency")))
                .map(o -> Fields.str(o, "operation")).filter(o -> !UNUSED.contains(o)).toList()), covered);
    }

    /** Whether a result has what Heaven answered, with what this SDK does not know. */
    private static void same(Example e, Object result) {
        String what = e.toString();
        var answer = e.answer;
        if (result instanceof Sandbox box) {
            assertEquals(answer, box.status(), what);
            assertEquals(Arrays.asList(answer.get("sandbox"), answer.get("name"), answer.get("state"), answer.get("run"), answer.get("labels")),
                    Arrays.asList(box.id(), box.name(), box.state(), box.run(), box.labels()), what);
            assertEquals(Fields.map(answer, "reason").get("code"), box.reason() == null ? null : box.reason().code(), what);
        } else if (result instanceof SandboxJob job) {
            assertEquals(Arrays.asList(answer.get("sandbox"), answer.get("job"), answer.get("state"), answer.get("exit_code"), answer.get("next"), answer.get("truncated")),
                    Arrays.asList(job.sandboxId(), job.id(), job.state(), job.exitCode(), job.next(), job.truncated()), what);
            boolean binary = "base64".equals(answer.get("encoding"));
            assertArrayEquals(binary ? decode(answer.get("stdout")) : Fields.text(answer, "stdout").getBytes(StandardCharsets.UTF_8), job.stdoutRaw(), what);
            assertEquals(Fields.map(answer, "reason").get("code"), job.reason() == null ? null : job.reason().code(), what);
        } else if (result instanceof Map<?, ?> map) {
            var read = new LinkedHashMap<Object, Object>(map);
            read.computeIfPresent("data", (name, data) -> Base64.getEncoder().encodeToString((byte[]) data));
            assertEquals(answer, read, what);
        } else {
            assertPlain(e, result);
        }
    }

    private static void assertPlain(Example e, Object result) {
        String what = e.toString();
        switch (e.operation) {
            case "list" -> assertEquals(e.answer.get("sandboxes"), ((List<?>) result).stream().map(box -> ((Sandbox) box).status()).toList(), what);
            case "jobs" -> assertEquals(Fields.rows(e.answer, "jobs").stream().map(job -> new SandboxJobSummary(Fields.str(job, "job"),
                    Fields.str(job, "submitted_at"), (Boolean) job.get("expired"))).toList(), result, what);
            case "snapshots", "previews" -> assertEquals(e.answer.get(e.operation), result, what);
            case "fs_list", "fs_search" -> assertEquals(Fields.rows(e.answer, "entries").stream().map(ContractTest::entry).toList(), result, what);
            case "fs_stat" -> assertEquals(entry(Fields.map(e.answer, "entry")), result, what);
            case "fs_exists" -> assertEquals(e.answer.get("exists"), result, what);
            case "fs_edit" -> assertEquals(e.answer.get("sha256"), result, what);
            case "fs_mkdir", "fs_remove", "fs_rename" -> assertNull(result, what);
            case "upload" -> assertEquals(Fields.longOrNull(e.answer, "bytes"), result, what);
            case "download" -> assertArrayEquals(e.raw, (byte[]) result, what);
            case "withdraw" -> assertEquals(e.answer.get("withdrawn"), result, what);
            case "input" -> assertEquals(switch (e.name) {
                case "nothing, to learn where to go on" -> new SandboxStdin(3, false);
                case "a command that has ended, so the offset is only repeated" -> "stdin_closed";
                case "less taken than sent", "only the end" -> 6L;
                default -> Fields.longOrNull(e.answer, "offset");
            }, result, what);
            default -> fail(what + " answered " + result);
        }
    }

    private static SandboxEntry entry(Map<String, Object> entry) {
        return new SandboxEntry(Fields.str(entry, "path"), Fields.str(entry, "kind"), Fields.longOrNull(entry, "size"));
    }

    private record Takes(String[] fields, BiConsumer<Sandbox, SandboxOptions> call) {}

    /** A field that the contract gains must not be out of a caller's reach. */
    @Test
    void everyFieldHasAnOptionAndZeroFalseAndNothingAreSent() {
        Map<String, Object> least = Map.ofEntries(Map.entry("name", "n"), Map.entry("size", "small"), Map.entry("nested", false),
                Map.entry("stop_after_seconds", 0), Map.entry("idle_timeout_seconds", 0), Map.entry("queue_timeout_seconds", 0),
                Map.entry("discard_memory", false), Map.entry("labels", Map.of()), Map.entry("copy_labels", true), Map.entry("budget_micros", 0),
                Map.entry("outbound", ""), Map.entry("snapshot", "base"), Map.entry("template", "t"), Map.entry("template_digest", "t"),
                Map.entry("cwd", ""), Map.entry("env", Map.of()), Map.entry("stdin", ""), Map.entry("encoding", "base64"), Map.entry("stdin_open", true),
                Map.entry("stdin_timeout_seconds", 0), Map.entry("execution_timeout_seconds", 1), Map.entry("force", false), Map.entry("parents", false), Map.entry("expected_sha256", "ab"));
        for (var takes : List.of(new Takes(Contract.CREATE_FIELDS, (box, o) -> box.api.create(o)), new Takes(Contract.FORK_FIELDS, Sandbox::fork),
                new Takes(Contract.CREATE_FIELDS, (box, o) -> box.api.getOrCreate("n", o)),
                new Takes(Contract.START_FIELDS, Sandbox::start), new Takes(Contract.STOP_FIELDS, Sandbox::stop), new Takes(Contract.PAUSE_FIELDS, Sandbox::pause),
                new Takes(Contract.RESUME_FIELDS, Sandbox::resume), new Takes(Contract.UPDATE_FIELDS, Sandbox::update), new Takes(Contract.DELETE_FIELDS, Sandbox::delete),
                new Takes(Contract.EXEC_FIELDS, (box, o) -> box.exec("true", o)), new Takes(Contract.CANCEL_JOB_FIELDS, (box, o) -> box.result("j").cancel(o)),
                new Takes(Contract.FS_MKDIR_FIELDS, (box, o) -> box.fs().mkdir("/a", o)),
                new Takes(Contract.FS_EDIT_FIELDS, (box, o) -> box.fs().edit("/a", "x", "", o)))) {
            for (String name : takes.fields) {
                if (OWN.contains(name)) continue;
                assertTrue(OPTIONS.containsKey(name) && least.containsKey(name), "no option sends " + name);
                try (var fake = new FakeHeaven().fallback(r -> r.path().equals("/v2/sandboxes/n") ? refusal(404, "not_found")
                        : r.path().endsWith("/fs") ? json(200, Map.of("sandbox", "s", "sha256", "ab".repeat(32))) : r.path().contains("/jobs/") || r.path().endsWith("/exec")
                        ? job("running") : sandbox("running"))) {
                    var options = new SandboxOptions().wait(false);
                    OPTIONS.get(name).accept(options, least.get(name));
                    takes.call.accept(fake.client().sandboxes().get("s"), options);
                    var body = fake.last().json();
                    assertTrue(body.containsKey(name), name + " was not sent: " + body);
                    assertEquals(least.get(name), body.get(name));
                    assertFalse(body.containsValue(null), body.toString());
                }
            }
        }
        // These are arguments of their methods. A new one needs a place there.
        for (var known : List.of(List.of(Contract.LIST_FIELDS, Set.of("state", "label", "limit", "cursor")), List.of(Contract.LOGS_FIELDS, Set.of("after", "wait_seconds")),
                List.of(Contract.STATUS_FIELDS, Set.of("wait_seconds")), List.of(Contract.RUN_FIELDS, Set.of("wait_seconds")),
                List.of(Contract.RESULT_FIELDS, Set.of("wait_seconds")), List.of(Contract.SNAPSHOT_FIELDS, Set.of("source_run")),
                List.of(Contract.INPUT_FIELDS, Set.of("offset", "data", "end")), List.of(Contract.TRANSFER_FIELDS, Set.of("run", "data")),
                List.of(Contract.PREVIEW_FIELDS, Set.of("visibility", "expires_in_seconds")), List.of(Contract.FS_LIST_FIELDS, Set.of("cursor", "limit")),
                List.of(Contract.FS_SEARCH_FIELDS, Set.of("cursor", "limit")), List.of(Contract.JOBS_FIELDS, Set.of("cursor", "limit")))) {
            assertEquals(known.get(1), Set.of((String[]) known.get(0)));
        }
    }

    @Test
    void anOptionThatIsFalseByDefaultIsLeftOutForAnOlderHeaven() {
        try (var fake = new FakeHeaven(sandbox("stopped"), sandbox("queued"), job("running"))) {
            var box = fake.client().sandboxes().get("s");
            box.fork(new SandboxOptions().copyLabels(false).wait(false));
            assertEquals(Map.of("source_run", "r"), fake.last().json());
            box.exec("true", new SandboxOptions().stdinOpen(false).wait(false));
            assertEquals(Map.of("command", "true"), fake.last().json());
        }
    }

    @Test
    void everyRefusalKeepsItsDetailsAndGoesAgainOnlyIfHeavenSaysSo() {
        for (var refusal : Fields.rows(FIXTURE, "refusals")) {
            String name = Fields.str(refusal, "name");
            var problem = with(Fields.map(Fields.map(refusal, "answer"), "error"), FUTURE);
            try (var fake = new FakeHeaven().fallback(r -> json(Fields.integerOrNull(refusal, "status"), Map.of("error", problem)))) {
                var e = assertThrows(HeavenException.class,
                        () -> fake.client().sandboxes().create(new SandboxOptions().name("web").idempotencyKey("mine")), name);
                assertEquals(problem, e.details(), name);
                assertEquals(Arrays.asList(problem.get("code"), problem.get("message"), refusal.get("status"), "mine", problem.get("field"), problem.get("permission"),
                        problem.get("state"), problem.get("run"), Fields.longOrNull(problem, "limit"), Fields.longOrNull(problem, "missing_micros"),
                        problem.get("retry_after_seconds")),
                        Arrays.asList(e.code(), e.getMessage(), e.status(), e.idempotencyKey(), e.field(), e.permission(), e.state(), e.run(), e.limit(), e.missingMicros(),
                                e.retryAfterSeconds()), name);
                assertEquals(Boolean.TRUE.equals(refusal.get("again")) ? 6 : 1, fake.seen.size(), name);
                assertEquals(e.status() == 503 || name.equals("outcome_unknown") || Boolean.TRUE.equals(problem.get("outcome_unknown")), e.outcomeUnknown(), name);
                assertTrue(fake.seen.stream().allMatch(r -> "mine".equals(r.key()) && Map.of("name", "web").equals(r.json())), name);
                assertEquals(refusal.get("known"), Contract.PROBLEM_CODES.containsKey(e.code()), name);
            }
        }
    }

    /**
     * A Heaven from before a field leaves it out. The first answers of the v2
     * API had no times of a command. Only the calls for files and open input,
     * which came later, insist on every field.
     */
    @Test
    void anAnswerOfAnOlderHeavenIsReadAsBefore() {
        var box = fields("sandbox", "s", "name", "web", "state", "running", "reason", null, "run", "r", "size", "small", "nested", false,
                "labels", Map.of("team", "web"), "protected", false, "created_at", "2026-12-21T20:15:38Z");
        var ended = json(200, fields("sandbox", "s", "job", "j", "state", "finished", "reason", null, "exit_code", 0, "stdout", "Linux\n", "stderr", "",
                "encoding", "utf-8", "truncated", false, "stdout_bytes", 6, "stderr_bytes", 0, "next", "6"));
        try (var fake = new FakeHeaven(json(200, box), json(200, Map.of("sandboxes", List.of(box, Map.of("sandbox", "a", "state", "paused")))), ended, ended,
                json(200, Map.of("sandbox", "s", "job", "j", "state", "finished", "exit_code", 3, "stdout", "x")),
                json(202, Map.of("sandbox", "s", "state", "stopping")))) {
            var api = fake.client().sandboxes();
            var got = api.get("s");
            assertEquals(Arrays.asList("s", "running", "r", Map.of("team", "web"), null), Arrays.asList(got.id(), got.state(), got.run(), got.labels(), got.reason()));
            // Without a cursor there are no more pages.
            assertEquals(List.of("s", "a"), api.list().stream().map(Sandbox::id).toList());
            assertEquals(2, fake.seen.size());
            for (var job : List.of(got.exec("uname"), got.result("j"))) {
                assertEquals(List.of("j", "s", "finished", 0, "Linux\n", false, "6"),
                        List.of(job.id(), job.sandboxId(), job.state(), job.exitCode(), job.stdout(), job.truncated(), job.next()));
            }
            var least = got.result("j");
            assertEquals(List.of(3, "x"), List.of(least.exitCode(), least.stdout()));
            var stopping = got.stop(new SandboxOptions().wait(false));
            assertEquals(Arrays.asList("stopping", null), Arrays.asList(stopping.state(), stopping.run()));
        }
    }

    @Test
    void aStateThatTheSdkDoesNotKnowIsKeptAndNotWaitedFor() {
        var reason = Map.of("code", "winter", "message", "It is cold.", "until", "spring");
        try (var fake = new FakeHeaven(sandbox("hibernating", "reason", reason, "restarted_at", "2026-12-22T14:02:05Z"), job("melting", "exit_code", 0))) {
            var box = fake.client().sandboxes().get("s");
            assertEquals(List.of("hibernating", "winter", "2026-12-22T14:02:05Z", reason),
                    List.of(box.state(), box.reason().code(), box.restartedAt(), box.status().get("reason")));
            assertSame(box, box.waitFor());
            assertEquals("melting", box.result("j").waitFor().state());
            assertEquals(2, fake.seen.size());
        }
    }

    @Test
    void anAnswerThatLacksWhatWasAskedForIsAnErrorAndNeverAGuess() {
        var entry = fields("path", "/a", "kind", "file");
        record Bad(Object answer, Consumer<Sandbox> call) {}
        for (var bad : List.of(new Bad(List.of(), box -> box.api.get("s")), new Bad(Map.of("error", Map.of("message", "No code.")), box -> box.fs().list("/").toList()),
                new Bad(Map.of("next_cursor", "c"), box -> box.api.list()), new Bad(fields("sandboxes", List.of(), "next_cursor", 5), box -> box.api.list()),
                new Bad(Map.of(), box -> box.api.snapshots()), new Bad(Map.of("pending", false), Sandbox::previews),
                new Bad(Map.of("pending", false), box -> box.withdraw("p", 1)), new Bad(Map.of(), box -> box.writeFile("/a", new byte[1])),
                new Bad(fields("sandbox", "s", "entries", List.of(entry)), box -> box.fs().list("/").toList()),
                new Bad(fields("sandbox", "s", "entries", List.of(), "next", 5), box -> box.fs().search("/", "a").toList()),
                new Bad(fields("sandbox", "s", "entries", List.of(), "next_cursor", 5), box -> box.fs().list("/").toList()),
                new Bad(fields("sandbox", "s"), box -> box.jobs().list().toList()),
                new Bad(fields("sandbox", "s", "jobs", List.of(fields("job", "j", "submitted_at", "2026-12-22T10:00:00Z"))), box -> box.jobs().list().toList()),
                new Bad(fields("sandbox", "s", "entry", entry), box -> box.fs().stat("/a")), new Bad(fields("sandbox", "s", "exists", "yes"), box -> box.fs().exists("/a")),
                new Bad(fields("sandbox", "s", "job", "j", "offset", -1, "closed", false), box -> box.api.attach(new SandboxJobReference("s", "j")).stdinStatus()),
                new Bad(fields("sandbox", "s", "job", "j", "offset", 1), box -> box.api.attach(new SandboxJobReference("s", "j")).stdinStatus()))) {
            try (var fake = new FakeHeaven(sandbox("running")).fallback(r -> r.path().endsWith("/jobs/j") ? job("running") : json(200, bad.answer))) {
                var box = fake.client(0).sandboxes().get("s");
                assertEquals("no_answer", assertThrows(HeavenException.class, () -> bad.call.accept(box), bad.answer.toString()).code(), bad.answer.toString());
            }
        }
    }
}
