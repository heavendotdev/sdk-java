# Heaven Java SDK

Fast, reliable, and cheap sandboxes for coding agents.

Run tests in a Linux VM from Java. Disconnect while a job runs,
retrieve its output by ID and [save the sandbox](https://heaven.dev/docs/saves) for later.

[Quickstart](https://heaven.dev/docs/getting-started) | [Java guide](https://heaven.dev/docs/sdks#java) | [Prices](https://heaven.dev/docs/spending#prices)

## Installation

Use Java 17 or newer. The SDK uses the JDK HTTP client and Jackson for JSON.
Add this dependency to your POM.

```xml
<dependency>
  <groupId>dev.heaven</groupId>
  <artifactId>heaven-sdk</artifactId>
  <version>0.7.0</version>
</dependency>
```

With Gradle, it is `implementation("dev.heaven:heaven-sdk:0.7.0")`. Without either,
`heaven-sdk-0.7.0.jar` and Jackson's three 2.18.12 jars (`jackson-databind`,
`jackson-core` and `jackson-annotations`) are the whole classpath.

## Project sandboxes

For local development, [install the CLI](https://heaven.dev/docs/cli#install)
and run `hvn auth login` once. The SDK uses your selected project.
After `hvn project use`, restart your program.

For apps and CI, set `HEAVEN_API_KEY` to a [project key](https://heaven.dev/docs/keys#permissions)
with `create`, `status`, `exec`, `result` and `destroy`. A key takes precedence
over your CLI sign-in. For another deployment, also set `HEAVEN_DOMAIN` to
its API hostname.

This [example](https://github.com/heavendotdev/sdk-java/blob/main/examples/Quickstart.java)
creates a sandbox with a 60-second running limit. It starts `uname -s`,
looks up the result by job ID, prints `Linux` and requests deletion on exit.

```java
import dev.heaven.sdk.Heaven;
import java.time.Duration;

public final class Quickstart {
    public static void main(String[] args) {
        var api = Heaven.fromEnvironment().sandboxes();
        var timeout = Duration.ofMinutes(1);
        try (var box = api.create(null, null, 60, timeout)) {
            var job = box.execDetached("uname -s", null);
            var result = box.result(job.job()).waitFor(timeout);
            if (result.exitCode() != 0) throw new IllegalStateException(result.text());
            System.out.print(result.text());
        }
    }
}
```

Use `createAsync` and `execAsync` for futures. For detached work save the ticket from `api.createDetached(null, null, 60, null)` and reconnect with `api.ticket(ticket)`. A timeout carries the operation ID in `HeavenException.operationId()`.

Check the current project and allowed actions with `api.project()`. For a suspended sandbox, `box.storage(null)` returns the storage record. Storage is free for paused sandboxes, stopped sandboxes and named snapshots. None of them expire. We’ll email you at least 30 days before introducing storage charges or retention limits.

### Fork a stopped sandbox

Use `Sandbox child = stopped.fork()` on the handle returned by stop. The new sandbox
has its own disk, identity and bill. The parent stays stopped. The disk
copy includes saved credentials. Grant `fork` and `create`, plus `status`
to wait for the child.

### Stop, suspend, start and resume

`box.stop()` saves the sandbox's files and closes it. `box.start()` runs it
again. `box.suspend()` saves memory on any non-nested sandbox.
`box.resume()` runs a suspended sandbox again.

```java
try (Sandbox box = api.create(null, "small", 600, Duration.ofMinutes(2))) {
    box.suspend(Duration.ofMinutes(2));
    box.resume("small", 600, Duration.ofMinutes(2));
}
```

Start and resume keep the original size, nesting mode and template version.
For a prepared template, take `size`, `nested`, the template ID and its digest
from the same project offer in `hvn sandbox templates --json`.

```java
api.createDetached(null, size, null, null, nested, id, digest)
```

A completed stop or suspend ticket reports phase `closed`, outcome
`suspended` and `persistence()` `files` or `memory`. The wait requires
`files` for a stop and `memory` for a suspend. A missing or different value
throws `sandbox_failed` with the ticket in `operationId()` and the final
status in `error().raw()`. Waiting never sends another change. Reading a
saved sandbox with `api.connect(id)` reports phase `suspended` with its
`persistence()`.

Each change has a `...Detached(..., requestId)` form that returns after
acceptance and an overload that waits up to a timeout. `box.delete()`
removes the sandbox for good, and `box.destroy()` does the same.

| Method | Request |
| --- | --- |
| `api.createDetached(name, size, seconds, requestId)` | `POST /v1/sandboxes` |
| `api.list()` | `GET /v1/sandboxes` |
| `api.connect(idOrName)` | `GET /v1/sandboxes/{id}` |
| `api.ticket(ticket)`, `box.waitFor(timeout)` | `GET /v1/sandbox-tickets/{ticket}` |
| `box.cancel()` | `POST /v1/sandbox-tickets/{ticket}/cancel` for queued work |
| `box.stop()`, `box.suspend()` | `POST /v1/sandboxes/{id}/stop` or `/suspend` |
| `box.start(size, seconds, timeout)`, `box.resume(size, seconds, timeout)` | `POST /v1/sandboxes/{id}/start` or `/resume` |
| `box.delete()`, `box.destroy()` | `DELETE /v1/sandboxes/{id}` |
| `box.execDetached(command, requestId)` | `POST /v1/sandboxes/{id}/exec` |
| `box.result(job)`, `box.logs(job, offset)` | `GET /v1/sandboxes/{id}/jobs/{job}` and `/logs` |
| `box.readFile(path)`, `box.writeFile(path, bytes)` | `GET` or `POST /v1/sandboxes/{id}/files?path=...` |
| `box.preview(port, ...)`, `box.previews()`, `box.withdraw(name, revision)` | `/v1/sandboxes/{id}/previews` and `/previews/withdraw` |
| `box.storage(save)`, `box.quote(seconds)`, `box.extend(quote, requestId)` | `/v1/sandboxes/{id}/storage`, `/storage/quote` and `/storage/extend` |
| `api.project()`, `api.wallet()` | `GET /v1/project/` and `GET /v1/project/wallet` |

Sandbox IDs, names, tickets and job IDs are 1 to 64 ASCII letters, digits,
dashes or underscores. Anything else is refused before sending. Every change
carries an `Idempotency-Key` and is sent again only as the same request.

### Resume an interrupted wait

When a status read fails after acceptance, `HeavenException.operationId()` holds the
lifecycle ticket or command job ID. Reconnect with `api.ticket(ticket).waitFor(timeout)`
for a lifecycle change or `box.result(job).waitFor(timeout)` for a job.
After reconnecting to a start or resume ticket, check that `box.phase()` is
`running`. For a stop or suspend ticket, check `box.persistence()`. A
cancelled start also ends the wait.

If you lost the first response before getting a ticket or job ID, retry
only with the original request ID and identical fields. A new ID can
start new work.

A timeout only stops the local wait. If creation times out before the
cleanup block starts, reconnect by ticket. You can cancel queued work
with the `cancel` scope or delete the sandbox if it started. Once
entered, the block deletes its sandbox on exit even if a command times
out. To keep work across disconnects, create the sandbox outside that
block and save its stable ID and ticket.

List entries expose the RFC 3339 creation time in `box.createdAt()`, or
`null` when absent. The single-call file methods support up to 1 MiB. Read logs from
the next byte offset while pending. Web previews are private by default.
Only share an expiring link or make a preview public when intended.

Use `box.transfer` for [resumable transfers](https://heaven.dev/docs/files#resumable) under `/work`.
Keep the ticket returned by `start`. Send up to 512 KiB of bytes per chunk
and verify the whole file with a SHA-256 digest at `commit`.

### Limit outbound access

Use `create(name, size, seconds, timeout, "off")` at creation to disable outbound access.
The setting survives a restart or resume. See [outbound access](https://heaven.dev/docs/sandboxes#outbound).

### Limit spending

To [pause after five quiet minutes](https://heaven.dev/docs/sandboxes#idle), pass `300, "memory"` after the outbound option in `createDetached` at creation. Use the files mode with nested VMs.

Use `budgetMicros` at creation to [cap lifetime sandbox compute](https://heaven.dev/docs/spending#sandbox-cap) in US microdollars. Each run must fit the remaining amount.

## Legacy Computers

[Export your work](https://pools.heaven.dev/docs/snapshots#export) before
Computers and pools close at the end of December 23, 2026 UTC.
See [Moving from Heaven Computers](https://heaven.dev/docs/pools).

For legacy requests only, set `HEAVEN_DOMAIN=pools.heaven.dev` and provide
your existing Computer API key through `HEAVEN_API_KEY` in the same process.
Keep these settings separate from sandbox clients. Never send a project
key to the legacy service.

```java
import dev.heaven.sdk.*;
import java.time.Duration;

Heaven heaven = Heaven.fromEnvironment();

Created created = heaven.computers().createAndWait(
        CreateRequest.builder().name("blog").pool("web").build(), Duration.ofMinutes(5));
if (created.ok()) {
    ExecResult r = heaven.exec("blog", "uname -a");
    System.out.println(r.exitCode() + " " + r.text());
}

for (Computer c : heaven.computers().all(ComputerFilter.builder().pool("web").states("failed").build())) {
    System.out.println(c.name() + " " + c.stateMessage());
}

heaven.computers().delete(java.util.List.of(created.computerId()), null);
```

Computer names have 3 to 58 characters. A prefix of digits followed by a hyphen is reserved for [web ports](https://pools.heaven.dev/docs/websites#development-ports).

| Method | Request | Answers |
| --- | --- | --- |
| `computers().list(filter)`, `list(filter, limit, after)` | `GET /v1/computer/` | `ComputerPage`: `computers`, `total` and `next` |
| `computers().all(filter[, pageSize])` | the same, page by page as it is iterated | each `Computer` |
| `computers().get(nameOrId)` | `GET /v1/computer/?computer=NAME` | `ComputerDetails`, with its latest `operations` |
| `computers().create(request)` | `POST /v1/computer/create` | `Accepted`: `operation`, `requestId`, `name`, `sshDest`, `url` |
| `computers().createAndWait(request, timeout)` | the create, then the wait | `Created`: the `Accepted` and the operation as the wait left it |
| `computers().delete(names, requestId)` | `POST /v1/computer/delete` | `DeleteResult`: one result per Computer |
| `operations().get(id)`, `operations().waitFor(id, timeout)` | `GET /v1/operation/` | `ComputerOperation` or `OperationGroup` |
| `exec(computer, command[, stdin])` | `POST /v1/computer/exec` | `ExecResult`: `output()` bytes, `exitCode()`, `text()` |
| `execStream(computer, command[, stdin])` | the same, `Accept: application/x-ndjson` | `ExecStream`: each `Chunk` of output as it arrives, then `exitCode()` |
| `files().upload(computer, path, source[, mode])` | `POST /v1/computer/exec?upload=PATH`, the bytes as the body | `UploadResult`: `path`, `bytes` |
| `files().download(computer, path, out)` | `GET /v1/computer/exec?download=PATH` | the bytes written |
| `command(name, fields[, requestId])` | the command's route in the catalog | `Response`: `data`, `status`, headers |
| `request(method, path, fields, requestId)` | the path given, on the client's origin | `Response` |

Each typed answer keeps the whole decoded object in `raw()`, so a field
Heaven adds is there before the SDK names it. Numbers keep their precision
(a whole number past a `long` is a `BigInteger`). `create` makes one
Computer; for `count`, `names` or `dry_run`, and for every other command,
use `command()` with the fields as the
[command reference](https://pools.heaven.dev/docs/reference/commands) names them:

```java
heaven.command("pool rename", Map.of("pool", "web", "name", "www"));
heaven.command("restart", Map.of("computers", List.of("a", "b")), myRequestId);
heaven.command("pool view", Map.of("pool", "web")).dataMap();
```

`command()` reads the catalog (`GET /v1/command/`) once, the way the
`heaven` program does, and sends each command to its route, so a command
added to Heaven works without a new SDK release.

### Exec

`exec` runs one command as `ssh NAME CMD` does, within the lobby's 30
seconds and 1 MiB of output. A non-zero exit is the answer
(`exitCode()`, `ok()`), not an exception. A silent command's output, which
the lobby sends as `null`, is zero bytes. `stdin` up to 1 MiB goes in the
JSON body; more is sent as the request body. A longer job starts itself in
the background (`nohup CMD >LOG 2>&1 &`) and is checked with another `exec`.

#### Streamed

`execStream` gives the output as the command writes it, standard output
and standard error apart, for commands that run longer than 30 seconds
(up to the lobby's hour) or whose output you want as it comes:

```java
try (ExecStream run = heaven.execStream("blog", "make test")) {
    int exit = run.copyTo(System.out, System.err); // or: for (ExecStream.Chunk c : run) { c.stderr(), c.data() }
    System.out.println("exit " + exit);
}
```

- Each `Chunk` is bytes as written (`data()`, or `text()` as UTF-8), not
  whole lines. A non-zero exit is `exitCode()`, not an exception.
- A refusal before the command starts (a missing or paused Computer, a key
  without `exec`, a busy host) throws `HeavenException` from `execStream`
  itself, as `exec` does.
- Once output has begun, a stream that ends without an exit status throws
  `ExecStreamException` (kind `unknown`) while you read it: the lobby's
  own error line (`fromHeaven()` true, its message says what happened), or
  a connection cut, a line that cannot be read, or the stream timeout
  (`fromHeaven()` false). The command may have run; check inside the
  Computer before running it again.
- It is never sent again by the SDK, and nothing is replayed: output
  already given is not given twice.
- Closing it (try-with-resources, or `close()` from another thread) before
  the exit status ends the request, which stops the command.
- It waits up to `streamTimeout` (61 minutes), not `requestTimeout`.

### Files

`files()` copies a file into a Computer or out of one, as `scp` does: as
the user commands run as, with the `exec` command, in a running Computer.
Both directions stream, so a file of any size takes the same memory.

```java
heaven.files().upload("blog", "/srv/site.tar", Path.of("site.tar"), 0644);
heaven.files().upload("blog", "/etc/app.conf", "port = 8080\n".getBytes(UTF_8));
heaven.files().download("blog", "/var/log/app.log", Path.of("app.log"));
heaven.files().download("blog", "/var/log/app.log", System.out);
```

- An upload's source is a `byte[]`, a local `Path` or an `InputStream`
  (read to its end and not closed). `mode`, such as `0644`, sets the
  file's permissions; without it a file already there keeps its own.
- Heaven writes an upload beside the old file and renames it over once
  the bytes are whole, so a refused or broken upload leaves the old file
  as it was. A refusal (a missing Computer, a path it may not write)
  comes before the source is read.
- A download to a `Path` writes beside it and renames over it once the
  file is whole, so a refusal or a download cut short leaves a file
  already there as it was. A replaced file keeps its permissions.
- A download to an `OutputStream` writes as the bytes arrive, so one cut
  short throws `DownloadCutException` (kind `unavailable`, `bytes()`
  says how many it wrote) after `out` has those bytes: discard them.
- A transfer runs as long as it keeps moving: one that makes no progress
  for `requestTimeout` ends. Time spent waiting on your stream doesn't
  count.

What is sent again after a lost connection or Heaven's `busy`,
`rate_limited`, `unavailable` or `unknown`:

| Transfer | Sent again |
| --- | --- |
| An upload from `byte[]` or a `Path` | from the start: replacing a file with the same bytes changes nothing more |
| An upload from an `InputStream` | only when the stream was never read. One read to its end whose answer is lost throws `unknown` (read the file to see whether it changed); one cut short before then throws `unavailable`, and the file is unchanged |
| A download to an `OutputStream` | only while no byte has arrived |
| A download to a `Path` | from the start |

### Waiting

`waitFor(id, timeout)` asks the lobby to wait, up to 10 minutes a request,
and answers the operation once it finishes. When the deadline comes first,
the lobby answers 503 `unknown` naming the operation (a group's may name
none); the SDK then reads the operation once by ID and answers it as it is,
still `accepted`: check `done()` and `ok()`. Any other `unknown`, and an
answer that was lost, cut short or not Heaven's, is thrown rather than
taken as a state. Waiting only reads.

### Errors

A refusal throws `HeavenException`. `kind()` is Heaven's kind (constants
on `HeavenException`: `NOT_FOUND`, `CONFLICT`, `PAYMENT_REQUIRED`, ...),
and `error()` is the error object as sent, as an `ApiError`: `message`,
`requestId`, `operationId`, `url` (the page that fixes it), `action`
(`command` and `line`, the command the message suggests), `retryAfter`, and
`raw`. `status()` is the HTTP status, `heavenRequestId()` the
`Heaven-Request-Id` to quote to support, and `fromHeaven()` says whether
the lobby sent it or the client made it for an answer it could not read.

```java
try {
    heaven.command("pool start", Map.of("pool", "web"));
} catch (HeavenException e) {
    if (e.is(HeavenException.PAYMENT_REQUIRED)) System.out.println("Pay at " + e.url());
    else System.out.println(e.kind() + ": " + e.getMessage() + (e.action() != null ? " (run: " + e.action().line() + ")" : ""));
}
```

A delete that some Computers refuse is not thrown: each refused Computer's
`error()` is in `failed()`.

### Retries and request IDs

A change that takes a request ID (`create`, `delete`, `restart`, the
snapshot changes and purchases: [HTTP API guide](https://pools.heaven.dev/docs/reference/retries))
always carries one as its `Idempotency-Key`: yours, or one the SDK makes.
The answer and any error carry it. Sending the change again with the same
ID answers the first attempt and never makes a second Computer, operation
or purchase.

```java
String rid = Heaven.newRequestId();
CreateRequest req = CreateRequest.builder().name("blog").pool("web").requestId(rid).build();
try {
    heaven.computers().create(req);
} catch (HeavenException e) {
    if (e.isUnknownOutcome()) heaven.computers().create(req); // the same create, answered as the first
    else throw e;
}
```

A request ID is 1 to 128 visible ASCII characters. Passing one to a command
that takes none is refused before sending.

The SDK sends a request again by itself up to `maxRetries` (2) more times,
waiting `retryAfter` (from the body or `Retry-After`) or backing off from
half a second; a wait over `maxRetryWait` (30 s) is thrown at once.

| Request | Sent again after |
| --- | --- |
| A read, or a change with a request ID | a lost connection, a timeout, an answer that isn't Heaven's (a proxy's 429 or 5xx, or one cut short), or Heaven's `busy`, `rate_limited`, `unavailable` or `unknown` |
| Any other change, `exec` included | a connection that was never made, or Heaven's own `busy`, `rate_limited` or `unavailable`, which say nothing changed |

A change without a request ID whose answer is lost, cut short or not
Heaven's throws `unknown` and is never sent again. A command in `exec` may
have run, so check inside the Computer before repeating it.

### Timeouts

| Setting | Default | Why |
| --- | --- | --- |
| `connectTimeout` | 10 s | a lobby that doesn't answer a connection is down; a connection never made is safe to retry |
| `requestTimeout` | 60 s | covers `exec`'s 30 seconds with room for the network (a judgment call) |
| `streamTimeout` | 61 min | `execStream`'s whole stream: the lobby stops a streamed command after an hour, and the minute more lets its last line arrive |
| an operation wait | its timeout plus 30 s a request | the lobby holds the request while it waits |

### The credential

- The key goes only to the client's origin, over HTTPS. `http://` is
  refused except to a loopback address (tests).
- Redirects are never followed. A 3xx throws kind `redirect`, so neither
  the key nor a change's body goes anywhere else.
- `request()` and catalog routes take only a path on that origin. A path
  with its own host, query, fragment, escape or dot segment is refused.
- `toString()` shows the origin, never the key; a `CreateRequest` never
  shows its setup script.

### Not in this version

- `export`.
- Live reads (`/v1/events`) and the operation stream.
- Typed methods beyond Computers, operations, `exec` and files: `command()`
  reaches the rest.
- Async methods. Calls block; a client is safe to share between threads.

## Tests

```sh
mvn test                        # the SDK against a stand-in lobby on a loopback port
scripts/check-consumer.sh       # installs the jar into a throwaway repository, then builds and runs
                                # consumer/ and examples/LegacyComputers.java against it
```

The stand-in's answers in `src/test/resources/fixtures` are copied from the
lobby's own (`web/apps/docs/generated/responses.json`). In this repository
`LobbyContractTest` fails when they, the routes the SDK sends to, or which
commands take a request ID differ from the lobby's (`tests/api_routes.json`,
`internal/commandinput/request_id_commands.json`); copy them again then. No
test uses a real key or reaches Heaven.
