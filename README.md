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
  <version>0.11.0</version>
</dependency>
```

With Gradle, it is `implementation("dev.heaven:heaven-sdk:0.11.0")`. Without either,
`heaven-sdk-0.11.0.jar` and Jackson's three 2.18.12 jars (`jackson-databind`,
`jackson-core` and `jackson-annotations`) are the whole classpath.

Version 0.10 uses a new API with new names. [Upgrade from 0.7](#upgrade-from-07)
lists them. Earlier versions keep working.

This release supports project sandboxes only. For legacy Computers and
pools, keep [version 0.7.0](https://github.com/heavendotdev/sdk-java/tree/v0.7.0)
and use `HEAVEN_DOMAIN=pools.heaven.dev` with a Computer key.
See [Moving from Heaven Computers](https://heaven.dev/docs/pools).

## Sign in

On your own computer, [install the CLI](https://heaven.dev/docs/cli#install)
and run `hvn auth login` once. The SDK uses the project you selected.
After `hvn project use`, restart your program.

For apps and CI, set `HEAVEN_API_KEY` to a [project key](https://heaven.dev/docs/keys#permissions)
with `create`, `status`, `exec`, `result` and `delete`. A key takes precedence
over your CLI sign-in. For another deployment, also set `HEAVEN_DOMAIN`.
A program that keeps its key elsewhere passes it with
`Heaven.builder().apiKey(key).build()`. Never put a key in your code.

## Run a command

```java
import dev.heaven.sdk.Heaven;
import dev.heaven.sdk.SandboxOptions;

public final class Quickstart {
    public static void main(String[] args) {
        var api = Heaven.fromEnvironment().sandboxes();
        var options = new SandboxOptions().stopAfterSeconds(300);
        try (var box = api.create(options)) {
            var job = box.exec("uname -s");
            if (job.exitCode() != 0) throw new IllegalStateException(job.stderr());
            System.out.print(job.stdout());
        }
    }
}
```

The `try` block deletes its sandbox at the end, also when your code throws or
your thread is interrupted, and `create` deletes one that does not start in
time. If the delete fails, you get an exception and the sandbox can still be
there. A program that is killed, or calls `System.exit` in the block, deletes
nothing. `stopAfterSeconds` limits what that costs: Heaven stops the sandbox 5
minutes after it started, which ends the charge. Its files stay, for free,
until you delete it.

`exec` waits until the command ends, however long it takes. A command that
exits with an error is a normal result, so check `exitCode()`. `timeout`
ends only the wait. The command keeps running.

```java
var job = box.exec("mvn -q verify", new SandboxOptions()
        .cwd("/work/app")
        .env(Map.of("CI", "1"))
        .onStdout(System.out::print));
```

`cwd` is the folder to run in, `/work` unless you set it. `env` adds
environment variables. `stdin` gives the command up to 1 MiB of input, as
text or bytes. `onStdout` and `onStderr` get the output as the command
writes it, and the result has all of it as well: the first 2 MiB and the
last 6 MiB of a longer output, with `truncated()` set. A callback that
throws ends the wait with that exception and leaves the command running.

A lost connection neither stops the command nor runs it twice. To end it,
call `job.cancel()`. What still runs after 10 seconds is killed, or at
once with `cancel(new SandboxOptions().force(true))`.

To limit how long a command may run, set `executionTimeoutSeconds`, from 1 to
86400. Heaven then ends it, also while nobody waits for it:

```java
var tests = box.exec("mvn -q verify", new SandboxOptions().executionTimeoutSeconds(600));
if (tests.state().equals("finished") && tests.exitCode() == 0) {
    System.out.println("The tests passed.");
} else if (tests.reason() != null && tests.reason().code().equals("execution_timeout")) {
    System.err.println("The tests took more than 10 minutes.");
}
```

Check `state()` as well as `exitCode()`. A command that was ended is `cancelled`,
and one that ends well on the signal still has the exit code 0.

`exec` takes a bash command line. To pass on text that you did not write,
such as a file name or a search, give each argument to `execArgv`. Spaces,
quotes, `$` and `*` have no special meaning there:

```java
var found = box.execArgv(List.of("grep", "-rn", "--", pattern, "/work"));
```

## Send input while a command runs

`stdin` gives a command all of its input at once, up to 1 MiB. To send more, or
to answer a program while it runs, start it with `stdinOpen(true)` and
`wait(false)` instead, write its input and close it. `exec` refuses `stdin` and
`stdinOpen` together, so send the first part with `writeStdin` too:

```java
var job = box.exec("sort", new SandboxOptions().stdinOpen(true).stdinTimeoutSeconds(120).wait(false));
job.writeStdin("pear\n");
job.writeStdin("apple\n");
job.closeStdin();
System.out.print(job.waitFor().stdout());
```

`writeStdin` takes text or bytes of any size. It returns once the command
has taken all of it, and says how many bytes the command has in all. Pass a
`Duration` as well to wait no longer than that. Threads can share a `job`,
and each write arrives whole.

When a write throws, the command keeps running. Write the same data again to
go on, and the command gets nothing twice. Until then other data and
`closeStdin` are refused with `stdin_conflict`, because any of the failed write
can still arrive. The exception is `stdin_closed`: the command ended or reads
no more, as `head -1` does after one line. How much of that write it has is
not known then.

Call `closeStdin` only when you have written everything. It returns once
Heaven confirms the end. To give up halfway, call `job.cancel()`.
`stdinTimeoutSeconds` covers a program that dies: Heaven cancels the command
when nothing was written for that long before the end. While you have nothing
to write, call `job.stdinStatus()` more often than that. It says that you are
still there, and how much input the command has.

A program that finds a command again, with `attach`, `result` or an `exec`
with the same idempotency key, says where its input goes on. Otherwise the
first `writeStdin` throws `stdin_offset`, unless the command has no input yet:

```java
var status = job.stdinStatus();
if (!status.closed()) {
    job.writeStdinAt(status.offset(), Arrays.copyOfRange(input, (int) status.offset(), input.length));
    job.closeStdin();
}
```

`job.writeStdinAt(0, input)` does the same with all of the input: what the
command has is skipped. The SDK cannot see whether it is the same input, so
only do this with the very same bytes. Let one program at a time write to a
command.

A sandbox that has run since before Heaven had this refuses `stdinOpen` with
`sandbox_outdated`, and an older Heaven with `invalid_request` and the
`field()` `stdin_open`. Nothing runs then. Stop and start the sandbox, or
send up to 1 MiB with `stdin`. A pause does not help.

## Keep a sandbox

`create` waits up to 5 minutes for the sandbox to run. If it does not start
in time, `create` deletes it and throws, so nothing can start later and
cost money unnoticed. Set `timeout` to wait for longer.

```java
var box = api.create(new SandboxOptions().name("web").labels(Map.of("team", "web")));
box = box.pause(); // Keeps memory, programs and files.
box = box.resume();
box = box.stop(); // Keeps the files.
var copy = box.fork(new SandboxOptions().name("web-copy").labels(Map.of("team", "web")));
box.delete();
copy.delete();
```

`getOrCreate` finds a sandbox by its name, and creates it when the project
has none. `created()` says which it was:

```java
var web = api.getOrCreate("web", new SandboxOptions().size("small"));
var box = web.sandbox().waitFor(); // It can still be starting or stopping.
if (box.state().equals("paused")) box = box.resume();
if (box.state().equals("stopped")) box = box.start();
```

A sandbox that is there stays as it is. The options are only for a new one.
Do not open the sandbox in a `try` block, which would delete it at the end
with everything that others have in it.

Unlike `create`, `getOrCreate` never deletes a sandbox, not even its own new
one: others can find it by its name at once. When its wait fails, takes too
long or is interrupted, the sandbox can still start or run, and cost money.
The exception's `sandbox()` has it. Wait for it again, or delete it if nobody
else uses it. With `wait(false)` a new sandbox comes back while it is still
in the queue.

A fork has no labels unless you give it some. `labels` on a fork are all
of its labels, and `Map.of()` gives it none. The original keeps its own.
With `copyLabels(true)` the fork starts from the labels the original has
when Heaven accepts the fork, and `labels` changes them: a value sets one
and `""` leaves one out. A repeat with the same idempotency key gets the
same fork with the same labels. This needs the `status` permission.

```java
var review = box.fork(new SandboxOptions().copyLabels(true).labels(Map.of("stage", "review", "team", "")));
```

`box.state()` is `queued`, `starting`, `running`, `pausing`, `stopping`,
`deleting`, `paused`, `stopped`, `deleted` or `failed`. When it is not what
you asked for, `box.reason()` has a `code` and a `message`. `box.status()` is
the whole answer of the API, including the price and the times. Storage is
free.

`box.restartedAt()` says when the sandbox last restarted from the inside
during this run, for example with `reboot`, or is null. Its programs from
before then have ended and its files are kept. The run and its charge go
on, and while it runs `box.reason()` is `restarted_inside`. A resume is no
restart, and a new run begins without one. `node_not_responding` means
that the node it runs on does not answer, unlike `not_responding` for a
sandbox that hangs. It may still run, and only the time that the node
confirms is charged. None of these ends a wait or makes the SDK send a
change again.

A nested sandbox can only stop, because its memory cannot be saved.

A sandbox runs until you stop or pause it. You can have it pause when nothing
uses it, or set an end time. Both can change at any time:

```java
box.update(new SandboxOptions().idleTimeoutSeconds(3600)); // Pause it after an hour without use. 0 is never.
box.update(new SandboxOptions().stopAfterSeconds(7200)); // Stop it 2 hours after it started. 0 is never.
```

A paused sandbox can also start from its files alone. Its programs are lost:
`box.start(new SandboxOptions().discardMemory(true))`.

`start`, `resume` and `fork` take `idleTimeoutSeconds` and
`stopAfterSeconds` too. A fork keeps the idle timeout of its original
unless you set another.

When Heaven has no room, a start waits in its queue. Set
`queueTimeoutSeconds`, from 1 to 86400, on `create`, `fork`, `start` or
`resume` to end it there in time. A start that is still queued then
never runs and costs nothing. A new sandbox ends as `failed` and a saved
one stays as it was, and `create` or the change throws a
`SandboxFailedException` whose `sandbox().reason().code()` is
`queue_expired`. That is different from your own `timeout`, which throws
a `SandboxTimeoutException` and, for a new sandbox, deletes it. To wait
through the whole queue time, set a `timeout` that is longer.

## Work with files

`box.fs()` reads, writes and copies the files of a running sandbox, and lists,
searches and changes them. A project key needs the `files` permission:

```java
var fs = box.fs();
if (!fs.exists("/work/app")) fs.mkdir("/work/app/logs", new SandboxOptions().parents(true));
fs.write("/work/app/config.json", "{\"debug\": true}".getBytes(StandardCharsets.UTF_8));
fs.edit("/work/app/config.json", "true", "false");
System.out.println(new String(fs.read("/work/app/config.json"), StandardCharsets.UTF_8));
for (var entry : fs.list("/work/app")) System.out.println(entry.kind() + " " + entry.size() + " " + entry.path());
fs.rename("/work/app/config.json", "/work/app/settings.json");
fs.remove("/work/app/settings.json");

fs.copyFromLocal(Path.of("project"), "/work/project");
fs.copyToLocal("/work/project/out", Path.of("out"));
```

- A relative path starts in `/work`, also the new path of `rename`. The
  entries you get have absolute paths.
- `read` and `write` hold the whole file in memory, whatever its size.
  `write` replaces a file, never a folder, and the folder it goes in has to
  exist. Only root can read a new file, until a command changes that.
- A `write` of more than 1 MiB goes as a copy. It takes no `idempotencyKey`,
  and refuses to write where a link is. A smaller one replaces the link.
- `copyFromLocal` and `copyToLocal` copy a file or a whole folder of any size,
  with its links, permissions and times. Nothing changes until all of it has
  arrived, and a copy to your computer never writes outside the folder you
  name, whatever the sandbox sends. The result counts the files and names the
  ones that were skipped or changed during the copy.
- `mkdir` and `rename` replace nothing. They throw `path_exists` if something
  is already there. With `parents`, a folder that is there is fine.
- `search(folder, text)` finds everything below a folder whose path from there
  contains `text`, so a folder that matches brings all that is in it. The text
  is no pattern, and upper and lower case count.
- `stat` throws `path_not_found` if nothing is there, and `exists` returns
  `false`. The code `not_found` is about the sandbox, or comes from a Heaven
  without these calls.
- `edit` replaces text that is in the file exactly once, and otherwise changes
  nothing. With `expectedSha256` it also changes nothing when the file is no
  longer the one that you read. It returns the digest of the new content for
  the next edit.
- An edit takes up to 1 MiB of old and new text together, in a file of up to
  1 MiB before and after. A new file takes the old one's place, so another
  hard link to it keeps the old content.
- `remove` leaves a folder that has something in it.

A sandbox that was started before Heaven had this feature answers
`sandbox_outdated`. Stop and start it. A pause does not help.

A loop over `list`, `search`, `box.jobs().list()` or `api.iterate()` reads the
next page only when it gets there. `toList()` reads them all.

## Go on after a restart

Pass `wait(false)` to get the sandbox or command as soon as Heaven has
accepted it. Save the sandbox's `run()`, or the command's `reference()`:

```java
var later = new SandboxOptions().wait(false);
var box = api.create(later);
box = api.getRun(box.run()).waitFor();

// The key becomes the ID of the command. Save it before you send anything.
var file = Path.of("job.json");
var key = Heaven.newIdempotencyKey();
Files.writeString(file, new SandboxJobReference(box.id(), key).toJson());
var job = box.exec("mvn verify", new SandboxOptions().idempotencyKey(key).wait(false));
```

If your program ends before `exec` returns, the file still says which command
it was. `attach` finds it, or throws `not_found` when it never started. The
same `exec` with the same key then starts it, and never runs it twice.

Any program with a key to the project finds the command again by it:

```java
var saved = SandboxJobReference.fromJson(Files.readString(file));
var job = api.attach(saved);
job.stream(saved.after(), chunk -> {
    if (chunk.truncated()) System.err.println("Some output is missing here.");
    System.out.writeBytes(chunk.stdoutRaw());
    System.err.writeBytes(chunk.stderrRaw());
});
var ended = job.waitFor();
System.out.println(ended.state() + " " + ended.exitCode());
```

`stream` follows the output until the command ends. To go on after the
output that you are done with, save `chunk.reference(chunk.next())` as you
go. That can be in the middle of a character, so pass on `stdoutRaw()` and
`stderrRaw()`. In one program, `stdout()` and `stderr()` keep such a
character for the next chunk. When Heaven no longer has some of the output,
a chunk is `truncated()`, and it is empty if nothing else is left.
[Reconnect.java](examples/Reconnect.java) is a whole program that does this.
It saves a new key before it creates the sandbox and replaces its file in one
step, so a stop at any point never leaves a second sandbox or command.

The JSON is `{"sandbox":"…","job":"…","after":"…"}`, the same in every
Heaven SDK. It has no key in it. Without `after`, or when that is null or
empty, the output comes from its start. `attach` never runs the command
again.

`attach` reads only the command, so a project key needs `result` for it and not
`status`. `job.sandboxId()` says where the command runs, and `job.sandbox()`
throws. To see or change the sandbox itself, read it, which needs `status`:

```java
var box = api.get(job.sandboxId()).waitFor();
if (box.state().equals("paused")) box = box.resume(); // The command goes on where it was.
```

With `wait(false)` it is up to you to delete the sandbox.

Find sandboxes with `api.get("web")` or
`api.list(List.of("running"), Map.of("team", "web"))`.

`box.jobs()` finds the commands of a sandbox. `list` has those of the last 90
days, newest first, also when the sandbox is stopped, and needs the `logs`
permission. `get` takes the ID, and the `next()` of the output that you are done
with. `stream` then goes on from there, and `waitFor()` still has all of the
output:

```java
for (var found : box.jobs().list()) System.out.println(found.submittedAt() + " " + found.id());
var again = box.jobs().get(saved.job(), saved.after());
again.stream(chunk -> System.out.writeBytes(chunk.stdoutRaw()));
```

A submission can appear in the list even if the sandbox was too busy to run it.
Heaven keeps output for 30 days. An older command is `expired()` in the list,
and `get` throws `not_found` for it.

## What each limit ends

| | What ends | What you see |
| --- | --- | --- |
| `timeout`, or interrupting your thread | Your wait. A command keeps running. A new sandbox of `create` or `fork` is deleted, one of `getOrCreate` stays. | `SandboxTimeoutException`, or the code `interrupted` |
| `job.cancel()` | The command | `state()` is `cancelled` |
| `executionTimeoutSeconds` | A command that still runs this long after it started | `state()` is `cancelled` with the reason `execution_timeout` |
| `stdinTimeoutSeconds` | A command whose input stopped before its end | `state()` is `cancelled`, and `stderr()` says why |
| `queueTimeoutSeconds` | A start that is still in the queue | `SandboxFailedException` with the reason `queue_expired` |
| `stopAfterSeconds` | The run. Files are kept. | Its commands are `cancelled` with the reason `sandbox_stopped` |

A cancelled command can still have an exit code: often 143, and 0 when it
ends well on the signal. `waitFor()` returns it then, so check that `state()`
is `finished` before you take `exitCode()` 0 for success. Without an exit code
`waitFor()` throws a `SandboxFailedException`, whose `command()` has the
output.

## Errors and retries

When Heaven is busy or restarting, or when the connection is lost, the SDK
sends the request again up to three times. It waits a little longer each
time, and at least as long as Heaven asks for. No repeat is done twice:
changes carry an idempotency key, and a cancel, a copy and command input go by
their own IDs and offsets instead. Set `maxRetries` on the builder
to change the number.

A wait, a stream or a copy that has begun goes on for up to 5 minutes
without an answer, within its own timeout. `create` and `fork` keep the
sandbox that Heaven accepted, so an outage of a few seconds neither makes a
second one nor deletes the first. When the wait does end, they delete the
new sandbox, or throw `cleanup_failed` with its ID when that fails too.
Interrupting your thread ends the wait in the same way.

A `create` or `fork` that you send again with your own `idempotencyKey` can
find a sandbox that has run since, with work in it. They never delete that one,
and `sandbox()` of the exception has it. They still delete one that is only
queued or starting. So a key belongs to one change: use it to send that change
again after the last call has ended, and never in two programs or threads at
once. One that gives up on the start would delete the sandbox of the other. A
try-with-resources block deletes its sandbox at the end, also one it found again.

A `HeavenException` has a `code()` to branch on and a message to show.
`retryAfterSeconds()` is set when only the time was wrong, `run()` and
`job()` say what it was about, `sandbox()` is a sandbox that is still there,
and `details()` has all that Heaven said.

`outcomeUnknown()` is true when a change may have been made although the call
threw: one of its tries got no usable answer, or a 503, or Heaven says that an
earlier request with the key went out. The code is that of the last try, so it
can be a refusal such as `wrong_state`. What to do depends on the change:

- With an `idempotencyKey()`, make the identical call again with that key in its
  options. That makes the change or says what became of it, and never makes it
  twice. After an `exec`, `job()` is the ID of the command that may run.
- With the code `outcome_unknown`, the sandbox did not confirm a change of
  `box.fs()`. The same key only gets this answer again, and a new key can make
  the change twice. Look at the path first, and then decide.
- `writeStdin`, `closeStdin` and `transfer` have no key. Make the same call
  again, with the same data at the same offset. Nothing arrives twice.
- After a copy into the sandbox, or a `write` of more than 1 MiB, the files may
  be in place. Look at them in the sandbox before copying them again.

```java
var fs = box.fs();
try {
    fs.mkdir("/work/out");
} catch (HeavenException e) {
    if (!e.outcomeUnknown() || e.code().equals("outcome_unknown")) throw e;
    fs.mkdir("/work/out", new SandboxOptions().idempotencyKey(e.idempotencyKey()));
}
```

| Code | What it means |
| --- | --- |
| `insufficient_credit` | The workspace needs more credit. `missingMicros()` says how much, in millionths of a US dollar. |
| `permission_missing` | The key lacks `permission()`. |
| `wrong_state` | The sandbox is in `state()`, which rules this out. |
| `no_answer` | No usable answer came back. `outcomeUnknown()` says whether a change may have been made. |
| `interrupted` | Your thread was interrupted. Its interrupt flag is still set. |
| `sandbox_failed` | The sandbox ended in another state than you asked for. |
| `job_failed` | The command has no exit code, for example because the sandbox stopped. |
| `name_taken` | Another sandbox or snapshot has this name. `getOrCreate` returns the sandbox instead. |
| `stdin_offset` | The command has more or less input than you wrote through this job. Say with `writeStdinAt` where yours goes on. |
| `stdin_conflict` | A write failed and may have arrived in part, so write the same data first. Or something else wrote to the command's input. |
| `stdin_closed` | The command takes no more input, and may not have all that you wrote. |
| `cleanup_failed` | A new sandbox did not start and could not be deleted. Delete it yourself. |
| `file_refused` | A copy or a change to a file was refused, for example because a download would write outside its folder. Nothing changed. |
| `path_not_found` | `box.fs()` found nothing at this path, or the folder for a new one is missing. |
| `outcome_unknown` | The sandbox did not confirm a change of `box.fs()`, so it may have been made. Look at the path before you send it again. |

See [all codes](https://heaven.dev/docs/reference/retries). A wait that takes
too long throws a `SandboxTimeoutException`. Call `waitFor()` on its
`sandbox()` or `command()` to go on waiting.

## More

- `box.upload` and `box.download` are the same as `copyFromLocal` and
  `copyToLocal` of `box.fs()`. `box.readFile` and `box.writeFile` carry up to
  1 MiB in one request. `box.transfer` sends
  [a file](https://heaven.dev/docs/files#resumable) in steps of your own.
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
| `box.status().get("checkpoint")` | Not needed. The save is ready once the stop or pause returns |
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
