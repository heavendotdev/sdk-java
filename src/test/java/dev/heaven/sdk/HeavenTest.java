package dev.heaven.sdk;

import static dev.heaven.sdk.FakeHeaven.DROP;
import static dev.heaven.sdk.FakeHeaven.ok;
import static dev.heaven.sdk.FakeHeaven.refusal;
import static dev.heaven.sdk.Lobby.data;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** The SDK against a loopback stand-in for the lobby, answering what the lobby answered for the docs. */
class HeavenTest {
    final List<Duration> slept = new ArrayList<>();

    Heaven client(FakeHeaven fake) {
        return client(fake, 2);
    }

    Heaven client(FakeHeaven fake, int retries) {
        Heaven h = Heaven.builder().apiKey("heaven1-test-key").baseUrl(fake.url())
                .maxRetries(retries).requestTimeout(Duration.ofSeconds(5)).build();
        h.sleeper = slept::add;
        return h;
    }

    static Map<String, Object> err(String kind, String message, Object... more) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", kind);
        m.put("message", message);
        for (int i = 0; i < more.length; i += 2) m.put((String) more[i], more[i + 1]);
        return m;
    }

    static Map<String, Object> withOp(Map<String, Object> data, String state) {
        Map<String, Object> op = new LinkedHashMap<>(Fields.map(data, "operation"));
        op.put("state", state);
        return Map.of("operation", op);
    }

    @Nested
    class Reads {
        @Test
        void listSendsFiltersAndReadsThePage() {
            try (FakeHeaven fake = new FakeHeaven(ok(data("computers/view")))) {
                ComputerFilter f = ComputerFilter.builder().pool("web").states("running", "failed").shared(false).build();
                ComputerPage page = client(fake).computers().list(f, 50, null);
                FakeHeaven.Seen req = fake.last();
                assertEquals("GET", req.method());
                assertEquals("/v1/computer/", req.path());
                assertEquals(Map.of("pool", List.of("web"), "states", List.of("running", "failed"), "shared", List.of("false"), "limit", List.of("50")), req.query());
                assertEquals("Bearer heaven1-test-key", req.header("authorization"));
                assertNull(req.header("idempotency-key"));
                assertEquals(2, page.total());
                assertEquals(List.of("my-api", "my-site"), page.computers().stream().map(Computer::name).toList());
                assertEquals("my-site@heaven.dev", page.computers().get(1).sshDest());
                assertNull(page.next());
            }
        }

        @Test
        void allReadsPageAfterPage() {
            Map<String, Object> first = new LinkedHashMap<>(data("computers/view"));
            Map<String, Object> second = new LinkedHashMap<>(first);
            List<Object> cs = Fields.list(first, "computers");
            first.put("computers", cs.subList(0, 1));
            first.put("next", "my-api");
            second.put("computers", cs.subList(1, 2));
            try (FakeHeaven fake = new FakeHeaven(ok(first), ok(second))) {
                List<String> names = new ArrayList<>();
                for (Computer c : client(fake).computers().all(ComputerFilter.builder().pool("web").build(), 1)) names.add(c.name());
                assertEquals(List.of("my-api", "my-site"), names);
                assertEquals(List.of("my-api"), fake.seen.get(1).query().get("after"));
            }
        }

        @Test
        void getReadsOneComputerWithItsOperations() {
            Map<String, Object> view = Map.of("computer", Map.of("id", "c-1", "name", "blog"), "state", "running", "pool_name", "web",
                    "ssh_dest", "blog@heaven.dev", "url", "https://blog.heaven.dev");
            Map<String, Object> op = Fields.map(data("operations/read"), "operation");
            try (FakeHeaven fake = new FakeHeaven(ok(Map.of("computer", view, "operations", List.of(op), "withheld", List.of("mail"))))) {
                ComputerDetails d = client(fake).computers().get("blog");
                assertEquals(List.of("blog"), fake.last().query().get("computer"));
                assertEquals("c-1", d.id());
                assertEquals("running", d.state());
                assertEquals("web", d.pool());
                assertEquals("complete", d.operations().get(0).state());
                assertEquals(List.of("mail"), d.withheld());
            }
        }

        @Test
        void gzippedAnswersAreRead() {
            try (FakeHeaven fake = new FakeHeaven(ok(data("computers/view")))) {
                fake.gzipAnswers = true;
                assertEquals(2, client(fake).computers().list(ComputerFilter.ALL).total());
                assertEquals("gzip", fake.last().header("accept-encoding"));
            }
        }

        @Test
        void largeIntegersKeepTheirPrecision() {
            String big = "123456789012345678901234567890";
            String body = "{\"version\":1,\"data\":{\"n\":" + big + ",\"x\":0.1}}";
            try (FakeHeaven fake = new FakeHeaven(FakeHeaven.raw(200, body, "application/json"))) {
                Map<String, Object> data = client(fake).request("GET", "/v1/plan/", null, null).dataMap();
                assertEquals(new BigInteger(big), data.get("n"));
                assertEquals("0.1", data.get("x").toString());
            }
        }

        @Test
        void aReadWhoseAnswerIsLostIsSentAgain() {
            try (FakeHeaven fake = new FakeHeaven(DROP, ok(data("computers/view")))) {
                assertEquals(2, client(fake).computers().list(ComputerFilter.ALL).total());
                assertEquals(2, fake.seen.size());
            }
        }

        @Test
        void aProxysErrorOnAReadIsUnavailableOnceRetriesRunOut() {
            try (FakeHeaven fake = new FakeHeaven().fallback(s -> FakeHeaven.raw(502, "<html>bad gateway</html>", "text/html"))) {
                HeavenException e = assertThrows(HeavenException.class, () -> client(fake).computers().list(ComputerFilter.ALL));
                assertEquals(HeavenException.UNAVAILABLE, e.kind());
                assertFalse(e.fromHeaven());
                assertEquals(3, fake.seen.size());
            }
        }
    }

    @Nested
    class Changes {
        @Test
        void createSendsTheCallersRequestIdAndAnswersTheOperation() {
            try (FakeHeaven fake = new FakeHeaven(ok(data("computers/create")))) {
                Accepted a = client(fake).computers().create(CreateRequest.builder().name("my-site").pool("web").requestId("create-my-site").build());
                FakeHeaven.Seen req = fake.last();
                assertEquals("/v1/computer/create", req.path());
                assertEquals("create-my-site", req.header("idempotency-key"));
                assertEquals(Map.of("name", "my-site", "pool", "web"), req.json());
                assertEquals("application/json", req.header("content-type"));
                assertEquals("create-my-site", a.requestId());
                assertEquals("accepted", a.operation().state());
                assertEquals("d2f29c29-7e7a-4106-a67d-4f3b80b8b493", a.operation().computerId());
                assertEquals("my-site@heaven.dev", a.sshDest());
            }
        }

        @Test
        void createWithoutAnIdStillSendsOne() {
            try (FakeHeaven fake = new FakeHeaven(ok(data("computers/create")))) {
                client(fake).computers().create(CreateRequest.builder().name("x").build());
                assertNotNull(fake.last().header("idempotency-key"));
            }
        }

        @Test
        void createAfterALostAnswerSendsTheSameRequestId() {
            try (FakeHeaven fake = new FakeHeaven(DROP, ok(data("computers/create")))) {
                client(fake).computers().create(CreateRequest.builder().name("my-site").build());
                assertEquals(2, fake.seen.size());
                assertEquals(fake.seen.get(0).header("idempotency-key"), fake.seen.get(1).header("idempotency-key"));
            }
        }

        @Test
        void aChangeStillUnansweredIsUnknownAndNamesItsRequestId() {
            try (FakeHeaven fake = new FakeHeaven().fallback(s -> DROP)) {
                CreateRequest r = CreateRequest.builder().name("blog").requestId("rid-1").build();
                HeavenException e = assertThrows(HeavenException.class, () -> client(fake).computers().create(r));
                assertTrue(e.isUnknownOutcome());
                assertEquals("rid-1", e.requestId());
                assertEquals(0, e.status());
                assertTrue(e.getMessage().contains("rid-1"));
                assertEquals(3, fake.seen.size());
                // Sending the same create again with the ID is the recovery.
                assertTrue(fake.seen.stream().allMatch(s -> "rid-1".equals(s.header("idempotency-key"))));
            }
        }

        @Test
        void heavensUnknownForAKeyedChangeIsSentAgainWithItsKey() {
            try (FakeHeaven fake = new FakeHeaven(refusal(503, err("unknown", "not yet known", "request_id", "rid-2")), ok(data("computers/create")))) {
                client(fake).computers().create(CreateRequest.builder().name("my-site").requestId("rid-2").build());
                assertEquals(2, fake.seen.size());
                assertEquals("rid-2", fake.seen.get(1).header("idempotency-key"));
            }
        }

        @Test
        void deleteAnswersEachComputerAndKeepsRefusalsAsValues() {
            Map<String, Object> d = new LinkedHashMap<>(data("computers/delete"));
            List<Object> results = new ArrayList<>(Fields.list(d, "results"));
            results.set(1, Map.of("computer", Map.of("id", "x", "name", "my-api"), "error", err("unavailable", "Not tried.")));
            d.put("results", results);
            try (FakeHeaven fake = new FakeHeaven(ok(d))) {
                DeleteResult r = client(fake).computers().delete(List.of("my-site", "my-api"), "del-1");
                assertEquals(Map.of("computers", List.of("my-site", "my-api")), fake.last().json());
                assertEquals("del-1", fake.last().header("idempotency-key"));
                assertEquals("accepted", r.results().get(0).operation().state());
                assertEquals(1, r.failed().size());
                assertEquals("unavailable", r.failed().get(0).error().kind());
                assertNotNull(r.recovery());
            }
        }

        @Test
        void createAndWaitAnswersTheFinishedOperation() {
            try (FakeHeaven fake = new FakeHeaven(ok(data("computers/create")), ok(withOp(data("operations/read"), "complete")))) {
                Created c = client(fake).computers().createAndWait(CreateRequest.builder().name("my-site").build(), Duration.ofMinutes(1));
                assertTrue(c.ok());
                assertEquals("my-site", c.name());
                assertEquals(List.of("/v1/computer/create", "/v1/operation/"), fake.paths());
            }
        }

        @Test
        void misuseIsRefusedBeforeSending() {
            assertThrows(IllegalArgumentException.class, () -> CreateRequest.builder().requestId(""));
            assertThrows(IllegalArgumentException.class, () -> CreateRequest.builder().requestId("x".repeat(129)));
            assertThrows(IllegalArgumentException.class, () -> CreateRequest.builder().requestId("has space"));
            assertThrows(IllegalArgumentException.class, () -> CreateRequest.builder().field("count", 3));
            assertThrows(IllegalArgumentException.class, () -> CreateRequest.builder().field("request_id", "x"));
            CreateRequest.builder().requestId("x".repeat(128));
        }
    }

    @Nested
    class Waiting {
        @Test
        void waitReadsUntilTheOperationFinishes() {
            try (FakeHeaven fake = new FakeHeaven(ok(withOp(data("operations/read"), "complete")))) {
                Operation op = client(fake).operations().waitFor("op-1", Duration.ofSeconds(90));
                assertTrue(op.ok());
                FakeHeaven.Seen req = fake.last();
                assertEquals(List.of("op-1"), req.query().get("operation"));
                assertEquals(List.of("true"), req.query().get("wait"));
                assertEquals(List.of("90s"), req.query().get("timeout"));
            }
        }

        @Test
        void aLongWaitIsAskedForTenMinutesAtATime() {
            try (FakeHeaven fake = new FakeHeaven(ok(withOp(data("operations/read"), "complete")))) {
                client(fake).operations().waitFor("op-1", Duration.ofHours(1));
                assertEquals(List.of("600s"), fake.last().query().get("timeout"));
            }
        }

        // The lobby answers a wait that ends before the operation does as
        // HTTP 503 kind=unknown with operation_id: the operation is read once
        // by ID and answered as it is.
        @Test
        void heavensUnknownAtTheDeadlineIsReconciledByOnePlainRead() {
            String id = "1c6f3a9e-8d2b-4e75-a041-6b9c2e7d3f18";
            try (FakeHeaven fake = new FakeHeaven(
                    refusal(503, err("unknown", "The operation is still in progress. Check again with `operation view " + id + "`.", "operation_id", id)),
                    ok(withOp(data("operations/read"), "accepted")))) {
                Operation op = client(fake).operations().waitFor(id, Duration.ofSeconds(1));
                assertEquals("accepted", op.state());
                assertFalse(op.done());
                assertEquals(2, fake.seen.size());
                assertEquals(List.of("true"), fake.seen.get(0).query().get("wait"));
                FakeHeaven.Seen read = fake.seen.get(1);
                assertEquals("GET", read.method());
                assertEquals(Map.of("operation", List.of(id)), read.query());
                assertTrue(fake.seen.stream().allMatch(s -> s.method().equals("GET")));
            }
        }

        @Test
        void aGroupsUnknownNamingNoOperationIsReconciledTheSameWay() {
            Map<String, Object> group = Map.of("operation", Map.of("id", "g-1", "kind", "pool snapshot create", "state", "accepted", "operations", List.of()));
            try (FakeHeaven fake = new FakeHeaven(refusal(503, err("unknown", "The operation is still in progress.")), ok(group))) {
                Operation op = client(fake).operations().waitFor("g-1", Duration.ofSeconds(1));
                assertInstanceOf(OperationGroup.class, op);
                assertEquals("accepted", op.state());
                assertEquals(2, fake.seen.size());
                assertNull(fake.seen.get(1).query().get("wait"));
            }
        }

        @Test
        void anUnknownNamingAnotherOperationIsThrown() {
            try (FakeHeaven fake = new FakeHeaven(refusal(503, err("unknown", "x", "operation_id", "other")))) {
                HeavenException e = assertThrows(HeavenException.class, () -> client(fake).operations().waitFor("op-1", Duration.ofSeconds(1)));
                assertEquals("other", e.operationId());
                assertEquals(1, fake.seen.size());
            }
        }

        @Test
        void aLostOrUnreadableWaitIsThrownNotGuessed() {
            for (FakeHeaven.Reply reply : List.of(DROP, FakeHeaven.cutShort("{\"version\":1,\"da"),
                    FakeHeaven.raw(503, "Service Unavailable", "text/plain"), FakeHeaven.raw(200, "{\"version\":1", "application/json"))) {
                try (FakeHeaven fake = new FakeHeaven(reply)) {
                    HeavenException e = assertThrows(HeavenException.class, () -> client(fake).operations().waitFor("op-1", Duration.ofSeconds(1)));
                    assertFalse(e.fromHeaven(), reply.toString());
                    // No read by ID follows: only the wait was sent. (The
                    // JDK's client sends a GET whose connection dropped once
                    // more by itself, which reads nothing new.)
                    assertTrue(fake.seen.stream().allMatch(s -> List.of("true").equals(s.query().get("wait"))), reply.toString());
                }
            }
        }

        @Test
        void heavensBusyIsWaitedOutAndTheWaitSentAgain() {
            try (FakeHeaven fake = new FakeHeaven(refusal(429, err("busy", "Busy.", "retry_after", 1)), ok(withOp(data("operations/read"), "failed")))) {
                Operation op = client(fake).operations().waitFor("op-1", Duration.ofSeconds(30));
                assertEquals("failed", op.state());
                assertTrue(op.done());
                assertFalse(op.ok());
                assertEquals(List.of(Duration.ofSeconds(1)), slept);
            }
        }
    }

    @Nested
    class Exec {
        @Test
        void execSendsJsonAndDecodesTheOutput() {
            try (FakeHeaven fake = new FakeHeaven(ok(data("exec/run")))) {
                ExecResult r = client(fake).exec("my-site", "uname -a", "in".getBytes(StandardCharsets.UTF_8));
                assertEquals(Map.of("computer", "my-site", "command", "uname -a", "stdin", "aW4="), fake.last().json());
                assertNull(fake.last().header("idempotency-key"));
                assertEquals(0, r.exitCode());
                assertTrue(r.text().startsWith("Linux my-site"));
            }
        }

        @Test
        void aNonzeroExitIsAResultNotAnError() {
            try (FakeHeaven fake = new FakeHeaven(ok(Map.of("output", "bm9wZQo=", "exit_code", 2)))) {
                ExecResult r = client(fake).exec("my-site", "false");
                assertEquals(2, r.exitCode());
                assertFalse(r.ok());
                assertEquals("nope\n", r.text());
            }
        }

        @Test
        void aSilentCommandsNullOutputIsNoBytesAndKeepsItsExitCode() {
            Map<String, Object> silent = new LinkedHashMap<>();
            silent.put("output", null);
            silent.put("exit_code", 3);
            try (FakeHeaven fake = new FakeHeaven(ok(silent))) {
                ExecResult r = client(fake).exec("my-site", "exit 3");
                assertArrayEquals(new byte[0], r.output());
                assertEquals(3, r.exitCode());
                assertEquals("", r.text());
            }
        }

        @Test
        void largeStdinIsSentAsTheBody() {
            byte[] big = new byte[Heaven.EXEC_JSON_STDIN_LIMIT + 1];
            try (FakeHeaven fake = new FakeHeaven(ok(Map.of("output", "", "exit_code", 0)))) {
                client(fake).exec("my-site", "wc -c", big);
                FakeHeaven.Seen req = fake.last();
                assertEquals(Map.of("computer", List.of("my-site"), "command", List.of("wc -c")), req.query());
                assertEquals("application/octet-stream", req.header("content-type"));
                assertEquals(big.length, req.body().length);
            }
        }

        @Test
        void execIsNeverSentTwiceAfterALostOrUnreadableAnswer() {
            for (FakeHeaven.Reply reply : List.of(DROP, FakeHeaven.raw(502, "bad gateway", "text/html"), FakeHeaven.raw(200, "garbage", "text/plain"))) {
                try (FakeHeaven fake = new FakeHeaven().fallback(s -> reply)) {
                    HeavenException e = assertThrows(HeavenException.class, () -> client(fake).exec("my-site", "make deploy"));
                    assertTrue(e.isUnknownOutcome(), reply.toString());
                    assertNull(e.requestId());
                    assertEquals(1, fake.seen.size());
                }
            }
        }

        @Test
        void execRefusedAsBusyIsSentAgainAfterRetryAfter() {
            try (FakeHeaven fake = new FakeHeaven(refusal(429, err("busy", "Busy.", "retry_after", 2)), ok(data("exec/run")))) {
                assertEquals(0, client(fake).exec("my-site", "uname -a").exitCode());
                assertEquals(List.of(Duration.ofSeconds(2)), slept);
            }
        }

        @Test
        void heavensUnknownIsNotSentAgainWithoutARequestId() {
            try (FakeHeaven fake = new FakeHeaven().fallback(s -> refusal(503, err("unknown", "Not yet known.")))) {
                HeavenException e = assertThrows(HeavenException.class, () -> client(fake).exec("my-site", "x"));
                assertTrue(e.fromHeaven());
                assertEquals(1, fake.seen.size());
            }
        }
    }

    @Nested
    class Errors {
        @Test
        void aRefusalKeepsEveryField() {
            Map<String, Object> e = err("payment_required", "Pay first.", "request_id", "rid", "operation_id", "op",
                    "url", "https://heaven.dev/billing", "action", Map.of("command", "pool start", "line", "pool start web"), "future_field", 7);
            try (FakeHeaven fake = new FakeHeaven(refusal(402, e).header("Heaven-Request-Id", "hrid"))) {
                HeavenException x = assertThrows(HeavenException.class, () -> client(fake).command("pool rename", Map.of("pool", "web", "name", "www")));
                assertEquals(HeavenException.PAYMENT_REQUIRED, x.kind());
                assertEquals("Pay first.", x.getMessage());
                assertEquals(402, x.status());
                assertEquals("rid", x.requestId());
                assertEquals("op", x.operationId());
                assertEquals("https://heaven.dev/billing", x.url());
                assertEquals(new ApiError.ErrorAction("pool start", "pool start web"), x.action());
                assertEquals("hrid", x.heavenRequestId());
                assertEquals(7, ((Number) x.error().raw().get("future_field")).intValue());
                assertTrue(x.fromHeaven());
            }
        }

        @Test
        void notFoundIsThrownAtOnce() {
            try (FakeHeaven fake = new FakeHeaven().fallback(s -> refusal(404, err("not_found", "No Computer nope.")))) {
                HeavenException e = assertThrows(HeavenException.class, () -> client(fake).computers().get("nope"));
                assertTrue(e.is(HeavenException.NOT_FOUND));
                assertEquals(1, fake.seen.size());
            }
        }

        @Test
        void aLongRetryAfterIsThrownRatherThanSlept() {
            try (FakeHeaven fake = new FakeHeaven(refusal(429, err("rate_limited", "Slow down.", "retry_after", 120)))) {
                HeavenException e = assertThrows(HeavenException.class, () -> client(fake).computers().list(ComputerFilter.ALL));
                assertEquals(120, e.retryAfter());
                assertTrue(slept.isEmpty());
            }
        }

        /** Its retry_after paces the caller. Sending it again is theirs to decide, with a request ID or without. */
        @Test
        void aPurchaseRefusedForNoRoomIsNeverSentAgain() {
            for (String requestId : new String[] {null, "buy-1"}) {
                try (FakeHeaven fake = new FakeHeaven(refusal(409, err("over_capacity", "No room right now.", "retry_after", 30)), ok(Map.of()))) {
                    HeavenException e = assertThrows(HeavenException.class,
                            () -> client(fake).request("POST", "/v1/organization/capacity/create", Map.of("plan", 4), requestId));
                    assertTrue(e.is(HeavenException.OVER_CAPACITY));
                    assertEquals(30, e.retryAfter());
                    assertEquals(1, fake.seen.size());
                    assertTrue(slept.isEmpty());
                }
            }
        }

        @Test
        void theHeaderCountsWhenTheBodyNamesNoWait() {
            try (FakeHeaven fake = new FakeHeaven(refusal(429, err("busy", "Busy.")).header("Retry-After", "3"), ok(data("computers/view")))) {
                client(fake).computers().list(ComputerFilter.ALL);
                assertEquals(List.of(Duration.ofSeconds(3)), slept);
            }
        }

        @Test
        void aKindThisSdkDoesNotKnowIsStillAHeavenException() {
            try (FakeHeaven fake = new FakeHeaven(refusal(418, err("teapot", "Short and stout.")))) {
                HeavenException e = assertThrows(HeavenException.class, () -> client(fake).computers().list(ComputerFilter.ALL));
                assertEquals("teapot", e.kind());
            }
        }

        @Test
        void nothingListeningIsUnavailableWithNothingSent() throws Exception {
            int port;
            try (ServerSocket s = new ServerSocket(0)) {
                port = s.getLocalPort();
            }
            Heaven h = Heaven.builder().apiKey("k").baseUrl("http://127.0.0.1:" + port).build();
            h.sleeper = slept::add;
            HeavenException e = assertThrows(HeavenException.class, () -> h.exec("my-site", "x"));
            assertEquals(HeavenException.UNAVAILABLE, e.kind());
            assertTrue(e.getMessage().contains("Nothing was sent"));
            assertEquals(2, slept.size(), "a connection never made is safe to try again, even for exec");
        }
    }

    @Nested
    class Commands {
        FakeHeaven lobby(FakeHeaven.Reply... replies) {
            List<FakeHeaven.Reply> all = new ArrayList<>();
            all.add(FakeHeaven.json(200, Lobby.CATALOG));
            all.addAll(List.of(replies));
            return new FakeHeaven(all.toArray(FakeHeaven.Reply[]::new));
        }

        @Test
        void aChangeWithoutARequestIdIsSentByItsRoute() {
            try (FakeHeaven fake = lobby(ok(Map.of("pool", "www")))) {
                Response r = client(fake).command("pool rename", Map.of("pool", "web", "name", "www"));
                assertEquals(List.of("/v1/command/", "/v1/pool/modify"), fake.paths());
                assertEquals(Map.of("pool", "web", "name", "www", "action", "rename"), fake.last().json());
                assertNull(fake.last().header("idempotency-key"));
                assertEquals("www", r.dataMap().get("pool"));
                assertEquals("req-from-fake", r.heavenRequestId());
            }
        }

        @Test
        void aCommandThatTakesARequestIdSendsTheCallersOrANewOne() {
            try (FakeHeaven fake = lobby(ok(data("computers/restart")), ok(data("computers/restart")))) {
                Heaven h = client(fake);
                h.command("restart", Map.of("computers", List.of("a")), "mine-1");
                assertEquals("mine-1", fake.last().header("idempotency-key"));
                assertEquals("restart", fake.last().json().get("action"));
                h.command("restart", Map.of("computers", List.of("a")));
                assertNotNull(fake.last().header("idempotency-key"));
                assertEquals(1, fake.paths().stream().filter("/v1/command/"::equals).count(), "the catalog is read once");
            }
        }

        @Test
        void aReadByAliasGoesInTheQuery() {
            try (FakeHeaven fake = lobby(ok(data("computers/view")))) {
                client(fake).command("ls", Map.of("pool", "web"));
                assertEquals("GET", fake.last().method());
                assertEquals(Map.of("pool", List.of("web")), fake.last().query());
            }
        }

        @Test
        void misuseIsRefusedBeforeSendingTheCommand() {
            try (FakeHeaven fake = lobby()) {
                Heaven h = client(fake);
                assertThrows(IllegalArgumentException.class, () -> h.command("no such", Map.of()));
                assertThrows(IllegalArgumentException.class, () -> h.command("help", Map.of()));
                assertThrows(IllegalArgumentException.class, () -> h.command("pool rename", Map.of(), "rid"));
                assertThrows(IllegalArgumentException.class, () -> h.command("restart", Map.of("request_id", "x")));
                assertEquals(List.of("/v1/command/"), fake.paths());
            }
        }

        @Test
        void anUnkeyedChangeIsNotRepeatedAfterALostAnswer() {
            try (FakeHeaven fake = lobby(DROP)) {
                HeavenException e = assertThrows(HeavenException.class, () -> client(fake).command("pool rename", Map.of("pool", "a", "name", "b")));
                assertTrue(e.isUnknownOutcome());
                assertEquals(2, fake.seen.size());
            }
        }

        @Test
        void heavensWordThatNothingChangedIsSentAgain() {
            try (FakeHeaven fake = lobby(refusal(503, err("unavailable", "Try again.")), ok(Map.of()))) {
                client(fake).command("pool rename", Map.of("pool", "a", "name", "b"));
                assertEquals(3, fake.seen.size());
            }
        }

        @Test
        void aProxysBusyOnAnUnkeyedChangeIsUnknownAndNotSentAgain() {
            try (FakeHeaven fake = lobby(FakeHeaven.raw(429, "slow down", "text/plain"))) {
                HeavenException e = assertThrows(HeavenException.class, () -> client(fake).command("pool rename", Map.of("pool", "a", "name", "b")));
                assertTrue(e.isUnknownOutcome());
                assertEquals(2, fake.seen.size());
            }
        }

        @Test
        void aKeyedChangeWaitsOutAProxysRetryAfterAndKeepsItsKey() {
            try (FakeHeaven fake = lobby(FakeHeaven.raw(503, "down", "text/plain").header("Retry-After", "4"), ok(data("computers/restart")))) {
                client(fake).command("restart", Map.of("computers", List.of("a")), "k-1");
                assertEquals(List.of(Duration.ofSeconds(4)), slept);
                assertEquals("k-1", fake.seen.get(1).header("idempotency-key"));
                assertEquals("k-1", fake.seen.get(2).header("idempotency-key"));
            }
        }
    }

    @Nested
    class TheCredential {
        @Test
        void redirectsAreNeverFollowed() {
            try (FakeHeaven elsewhere = new FakeHeaven(ok(Map.of()));
                    FakeHeaven fake = new FakeHeaven().fallback(s -> FakeHeaven.raw(307, "", "text/plain").header("Location", elsewhere.url() + "/v1/computer/create"))) {
                HeavenException e = assertThrows(HeavenException.class, () -> client(fake).computers().create(CreateRequest.builder().name("x").build()));
                assertEquals(HeavenException.REDIRECT, e.kind());
                assertEquals(307, e.status());
                assertEquals(1, fake.seen.size());
                assertTrue(elsewhere.seen.isEmpty());
            }
        }

        @Test
        void aPathCannotNameAnotherOriginOrEscape() {
            try (FakeHeaven fake = new FakeHeaven()) {
                Heaven h = client(fake);
                for (String p : List.of("https://evil.example/v1/", "//evil.example/v1/", "/\\evil.example", "v1/computer/", "/v1/../admin",
                        "/v1/computer/?x=1", "/v1/#f", "/v1/@evil", "/v1/%2e%2e/")) {
                    assertThrows(IllegalArgumentException.class, () -> h.request("GET", p, null, null), p);
                }
                assertTrue(fake.seen.isEmpty());
            }
        }

        @Test
        void plainHttpIsForLoopbackOnly() {
            for (String ok : List.of("http://127.0.0.1:8080", "http://localhost", "http://[::1]:9", "https://heaven-staging.dev")) {
                Heaven.builder().apiKey("k").baseUrl(ok).build();
            }
            for (String bad : List.of("http://heaven.dev", "http://127.evil.example", "https://u:p@heaven.dev", "https://heaven.dev/v1",
                    "https://heaven.dev?x", "ftp://heaven.dev", "heaven.dev")) {
                assertThrows(IllegalArgumentException.class, () -> Heaven.builder().apiKey("k").baseUrl(bad).build(), bad);
            }
        }

        @Test
        void theDomainPicksTheOriginAndTheKeyIsNotShown() {
            Heaven h = Heaven.builder().apiKey("heaven1-secret").domain("heaven-staging.dev").build();
            assertEquals("https://heaven-staging.dev", h.origin().toString());
            assertFalse(h.toString().contains("secret"));
            assertFalse(CreateRequest.builder().setupScript("TOKEN=secret").build().toString().contains("secret"));
        }

        @Test
        void aReadCarriesNoRequestId() {
            try (FakeHeaven fake = new FakeHeaven()) {
                assertThrows(IllegalArgumentException.class, () -> client(fake).request("GET", "/v1/computer/", null, "rid"));
            }
        }
    }
}
