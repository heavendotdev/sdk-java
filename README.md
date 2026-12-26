# Heaven Java SDK

Create Linux sandboxes and run commands in them from Java.

## Install

Use Java 17 or newer. Add this dependency to your POM:

```xml
<dependency>
  <groupId>dev.heaven</groupId>
  <artifactId>heaven-sdk</artifactId>
  <version>0.11.1</version>
</dependency>
```

With Gradle, it is `implementation("dev.heaven:heaven-sdk:0.11.1")`. Without
either, `heaven-sdk-0.11.1.jar` and Jackson's `jackson-databind`,
`jackson-core` and `jackson-annotations` 2.18.12 are the whole classpath.

## Sign in

On your computer, the SDK uses the CLI's sign-in and the project you chose
with `hvn project use`. [Install the CLI](https://heaven.dev/docs/cli#install)
and sign in once:

```sh
hvn auth login
```

In an app, a CI job or on a server, set `HEAVEN_API_KEY` to a
[project key](https://heaven.dev/docs/keys#create). The first program needs the
permissions `create`, `status`, `exec`, `result` and `delete`.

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

It creates a sandbox, runs `uname -s` in it, prints `Linux` and deletes the
sandbox when the `try` block ends, also when your code fails. It costs less
than a cent.

If the delete fails, you get an exception and the sandbox can still be there. A
program that is killed deletes nothing. The end time limits what that costs:
Heaven stops the sandbox 5 minutes after it started. Its files stay, for free,
until you delete it.

## Read the result

```java
var job = box.exec("npm test", new SandboxOptions()
        .cwd("/work/app")
        .env(Map.of("CI", "1"))
        .onStdout(System.out::print));
if (!job.state().equals("finished") || job.exitCode() != 0) throw new IllegalStateException(job.stderr());
```

`exec` runs a line of bash as root and waits until it ends. A command that
fails still returns a result. It succeeded when its `state()` is `finished` and
its exit code is 0.

To pass text that you didn't write, such as a file name, give each argument to
`execArgv`. Bash runs none of it:

```java
box.execArgv(List.of("grep", "-rnF", "--", text, "/work/app"));
```

## Come back to a command

```java
var box = api.create(new SandboxOptions().stopAfterSeconds(3600));
var job = box.exec("npm test", new SandboxOptions().wait(false));
System.out.println(box.id() + " " + job.id());
```

With `wait(false)`, `exec` returns once the command has started. The command
and its sandbox go on when your program ends. Another program finds them by
their IDs:

```java
var box = api.get(sandboxId);
var job = box.jobs().get(jobId).waitFor();
System.out.print(job.stdout());
box.delete();
```

`job.cancel()` ends a command and everything it started.

## Read and write files

```java
var fs = box.fs();
fs.write("/work/app/config.json", config.getBytes(StandardCharsets.UTF_8));
byte[] data = fs.read("/work/app/config.json");
fs.copyFromLocal(Path.of("app"), "/work/app");
fs.copyToLocal("/work/app/dist", Path.of("dist"));
```

A key needs the `files` permission. `write` replaces the whole file, and its
folder must exist. The copies take a file or a whole folder of any size.

## Pause, stop and resume

```java
box = box.pause(); // Keeps memory, programs and files.
box = box.resume();
box = box.stop(); // Keeps the files.
box = box.start();
box.delete(); // Removes the files too.
```

Each call returns the sandbox in its new state. A paused or stopped sandbox
costs nothing. To pause it after an hour without use, call
`box.update(new SandboxOptions().idleTimeoutSeconds(3600))`.

## Open a preview

```java
var web = box.preview(3000);
System.out.println(web.get("url"));
```

The `url` opens the app on port 3000 in a browser, for people in the project. A
program opens the `origin` with a project key that has the `preview`
permission, in the header `Heaven-Api-Key`.

## Errors

```java
try {
    api.create(new SandboxOptions().name("worker"));
} catch (HeavenException e) {
    if (!e.code().equals("insufficient_credit")) throw e;
    System.err.println(e.getMessage());
}
```

A `HeavenException` has a `code()` to branch on and a message to show. The SDK
sends a request again up to five times when Heaven is busy or the connection
is lost. A call that failed can still have made its change. Then
`e.outcomeUnknown()` is true, and the same call with `e.idempotencyKey()` in
its options gets what became of the first one. See
[retries](https://heaven.dev/docs/reference/retries#retry).

The [SDK guide](https://heaven.dev/docs/sdks) has the rest.
