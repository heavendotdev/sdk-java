# Heaven Java SDK

Fast, reliable, and cheap sandboxes for coding agents.

Run code in a Linux VM from Java. Commands keep running when you
disconnect, and you can [save the sandbox](https://heaven.dev/docs/saves) for later.

[Quickstart](https://heaven.dev/docs/getting-started) | [Java guide](https://heaven.dev/docs/sdks#java) | [Prices](https://heaven.dev/docs/spending#prices)

## Installation

Use Java 17 or newer. The SDK uses the JDK HTTP client and Jackson for JSON.
Add this dependency to your POM.

```xml
<dependency>
  <groupId>dev.heaven</groupId>
  <artifactId>heaven-sdk</artifactId>
  <version>0.10.0</version>
</dependency>
```

With Gradle, it is `implementation("dev.heaven:heaven-sdk:0.10.0")`. Without either,
`heaven-sdk-0.10.0.jar` and Jackson's three 2.18.12 jars (`jackson-databind`,
`jackson-core` and `jackson-annotations`) are the whole classpath.

Version 0.10 uses a new API with new names. [Upgrade from 0.7](#upgrade-from-07)
lists them. Earlier versions keep working.

This release supports project sandboxes only. For legacy Computers and
pools, keep [version 0.7.0](https://github.com/heavendotdev/sdk-java/tree/v0.7.0)
and use `HEAVEN_DOMAIN=pools.heaven.dev` with a Computer key.
See [Moving from Heaven Computers](https://heaven.dev/docs/pools).

## Run a command

On your own computer, [install the CLI](https://heaven.dev/docs/cli#install)
and run `hvn auth login` once. The SDK uses the project you selected.
After `hvn project use`, restart your program.

For apps and CI, set `HEAVEN_API_KEY` to a [project key](https://heaven.dev/docs/keys#permissions)
with `create`, `status`, `exec`, `result` and `delete`. A key takes precedence
over your CLI sign-in. For another deployment, also set `HEAVEN_DOMAIN`.

```java
import dev.heaven.sdk.Heaven;

public final class Quickstart {
    public static void main(String[] args) {
        var api = Heaven.fromEnvironment().sandboxes();
        try (var box = api.create()) {
            var job = box.exec("uname -s");
            if (job.exitCode() != 0) throw new IllegalStateException(job.stderr());
            System.out.print(job.stdout());
        }
    }
}
```

The `try` block always deletes its sandbox, also when your code throws or
your thread is interrupted.

`exec` waits until the command ends, however long it takes. A command that
exits with an error is a normal result, so check `exitCode()`. `timeout`
ends only the wait. The command keeps running.

## Keep a sandbox

`create` waits up to 5 minutes for the sandbox to run. If it does not start
in time, `create` deletes it and throws, so nothing can start later and
cost money unnoticed. Set `timeout` to wait for longer.

```java
var box = api.create(new SandboxOptions().name("web").labels(Map.of("team", "web")));
box = box.pause(); // Keeps memory, programs and files.
box = box.resume();
box = box.stop(); // Keeps the files.
var copy = box.fork(new SandboxOptions().name("web-copy"));
box.delete();
copy.delete();
```

`box.state()` is `queued`, `starting`, `running`, `pausing`, `stopping`,
`deleting`, `paused`, `stopped`, `deleted` or `failed`. When it is not what
you asked for, `box.reason()` has a `code` and a `message`. `box.status()` is
the whole answer of the API, including the price and the times. Storage is
free.

A nested sandbox can only stop, because its memory cannot be saved.

A sandbox runs until you stop or pause it. You can have it pause when nothing
uses it, or set an end time. Both can change at any time:

```java
box.update(new SandboxOptions().idleTimeoutSeconds(3600)); // Pause it after an hour without use. 0 is never.
box.update(new SandboxOptions().stopAfterSeconds(7200)); // Stop it 2 hours after it started. 0 is never.
```

A paused sandbox can also start from its files alone. Its programs are lost:
`box.start(new SandboxOptions().discardMemory(true))`.

## Go on after a restart

Pass `wait(false)` to get the sandbox or command as soon as Heaven has
accepted it. Save its ID, and read it again later:

```java
var later = new SandboxOptions().wait(false);
var box = api.create(later);
box = api.getRun(box.run()).waitFor();

var job = box.exec("mvn verify", later);
box.result(job.id()).stream(chunk -> System.out.print(chunk.stdout()));
```

With `wait(false)` it is up to you to delete the sandbox.

Find sandboxes with `api.get("web")` or
`api.list(List.of("running"), Map.of("team", "web"))`.

## Errors and retries

When Heaven is busy or restarting, or when the connection is lost, the SDK
sends the request again up to three times. It waits a little longer each
time, and at least as long as Heaven asks for. Every change carries an
idempotency key, so it is never done twice. Set `maxRetries` on the builder
to change the number.

A `HeavenException` has a `code()` to branch on and a message to show.

| Code | What it means |
| --- | --- |
| `insufficient_credit` | The workspace needs more credit. `missingMicros()` says how much, in millionths of a US dollar. |
| `permission_missing` | The key lacks `permission()`. |
| `wrong_state` | The sandbox is in `state()`, which rules this out. |
| `no_answer` | No usable answer came back. A change may have been made. Send it again with the same `idempotencyKey()` to find out. |
| `interrupted` | Your thread was interrupted. Its interrupt flag is still set. |
| `sandbox_failed` | The sandbox ended in another state than you asked for. |
| `job_failed` | The command has no exit code, for example because the sandbox stopped. |
| `cleanup_failed` | A new sandbox did not start and could not be deleted. Delete it yourself. |

See [all codes](https://heaven.dev/docs/reference/retries). A wait that takes
too long throws a `SandboxTimeoutException`. Call `waitFor()` on its
`sandbox()` or `command()` to go on waiting.

## More

- `box.readFile` and `box.writeFile` carry up to 1 MiB. `box.transfer` sends
  [larger files](https://heaven.dev/docs/files#resumable) in steps.
- `box.snapshot("base")` names the disk of a stopped or paused sandbox,
  including any credentials on it. `new SandboxOptions().snapshot("base")`
  starts from it.
- `box.preview(3000)` gets a private web address for a port. Its `url` is for a
  browser. A program opens its `origin` with a project key that has the `preview`
  permission in the header `Heaven-Api-Key`.
- `stopAfterSeconds` sets an end time, and `idleTimeoutSeconds` changes
  [when an unused sandbox pauses](https://heaven.dev/docs/sandboxes#idle).
- `outbound("off")` or `outbound("domains:github.com")` limits
  [what the sandbox can reach](https://heaven.dev/docs/sandboxes#outbound).
- `budgetMicros` caps [what one sandbox may cost](https://heaven.dev/docs/spending#sandbox-cap).

## Upgrade from 0.7

| 0.7 | 0.10 |
| --- | --- |
| `create(name, size, seconds, timeout)` and the other argument lists | `create(new SandboxOptions().name(…).size(…).stopAfterSeconds(…).timeout(…))` |
| `idleSeconds`, `onIdle` | `idleTimeoutSeconds` |
| `createDetached`, `execDetached` and the other `…Detached` methods | The same method with `new SandboxOptions().wait(false)` |
| `requestId`, `newRequestId()` | `idempotencyKey`, `newIdempotencyKey()` |
| `connect(id)`, `ticket(ticket)` | `get(id)`, `getRun(run)` |
| `createFromSnapshot(name)` | `create(new SandboxOptions().snapshot(name))` |
| `suspend`, `destroy` | `pause`, `delete` |
| `box.phase()`, `persistence()`, `pending()` | `box.state()` |
| `box.ticket()` | `box.run()` |
| `box.status().get("checkpoint")` | `box.status().get("protected")` |
| `job.job()`, `job.text()`, `job.output()` | `job.id()`, `stdout()` and `stderr()`, `stdoutRaw()` and `stderrRaw()` |
| `job.pending()` | `job.state().equals("running")` |
| `logs(job, 5)` | `logs(job, earlier.next())` |
| `error.kind()`, `retryAfter()`, `operationId()` | `error.code()`, `retryAfterSeconds()`, `run()` or `job()` |
| `client.request(…).data()` | `client.request(…)` |
| `wallet().get("available")` and other amounts | `wallet().get("available_micros")` |
| `createAsync`, `execAsync` | `CompletableFuture.supplyAsync(() -> box.exec(command), executor)` |
| `maxRetryWait`, `streamTimeout` | Removed. The SDK waits as long as Heaven asks, up to a minute. |
| `quote`, `extend`, `storage(save)` | `storage()`. Storage is free and never expires. |

Times are RFC 3339 text. `create` deletes a sandbox that does not start in
time, and `exec` waits until the command ends.
