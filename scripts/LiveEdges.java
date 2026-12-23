import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.heaven.sdk.Heaven;
import dev.heaven.sdk.HeavenException;
import dev.heaven.sdk.Sandbox;
import dev.heaven.sdk.SandboxCopy;
import dev.heaven.sdk.SandboxFailedException;
import dev.heaven.sdk.SandboxJob;
import dev.heaven.sdk.SandboxOptions;
import dev.heaven.sdk.SandboxTimeoutException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * The installed SDK against a disposable deployment with real sandboxes,
 * through a proxy that loses answers after the work is done and stands in
 * for Heaven while it is away. Run it with scripts/live-edges.sh. Every
 * sandbox it makes carries the label edge=RUN and a stop time, and is
 * deleted at the end.
 */
public final class LiveEdges {
    private static final String RUN = "e" + Long.toString(System.currentTimeMillis(), 36);
    private static final String SIZE = System.getenv().getOrDefault("HEAVEN_TEST_SIZE", "small");
    private static final List<String> FAILED = new ArrayList<>();
    private static final List<String> SKIPPED = new ArrayList<>();
    private static final String OLDER = "a site from before queue deadlines and fork labels";
    /** The cases to run: those whose names contain one of the arguments, or all. */
    private static List<String> only = List.of();
    private static Heaven direct;
    private static Proxy proxy;

    public static void main(String[] args) throws Exception {
        String origin = System.getenv("HEAVEN_TEST_ORIGIN");
        if (origin == null) throw new IllegalStateException("Set HEAVEN_TEST_ORIGIN and HEAVEN_API_KEY to a disposable deployment.");
        only = List.of(args);
        direct = Heaven.builder().baseUrl(origin).build();
        proxy = new Proxy(URI.create(origin));
        Path scratch = Files.createTempDirectory("heaven-live-edges");
        try {
            run("an outage after create", LiveEdges::outageAfterCreate);
            run("a wait that ends during an outage", LiveEdges::waitEndsDuringOutage);
            run("an interrupt during the wait", LiveEdges::interruptDuringWait);
            run("detached work and a repeated create", LiveEdges::detachedAndRepeated);
            run("start, resume and fork during outages", LiveEdges::startsDuringOutages);
            run("commands", LiveEdges::commands);
            run("a restart from the inside", LiveEdges::restarts);
            run("folders", () -> folders(scratch));
            run("interrupted folders", () -> interruptedFolders(scratch));
            run("copies beyond eight and lost final answers", () -> manyCopies(scratch));
            run("a folder that the sandbox's own code packs", () -> packedBySandbox(scratch));
            run("queue deadlines that this site takes", LiveEdges::queueDeadlines);
            run("fork labels that this site takes", LiveEdges::forkLabels);
            run("fork labels that Heaven copies", LiveEdges::copiedLabels);
            run("starts while there is no room", LiveEdges::noRoom);
            run("the Java examples of the docs", () -> docsExamples(scratch));
            // Only against a site from before queue deadlines and fork labels.
            if (only.contains("older-site")) go(OLDER, LiveEdges::olderSite);
        } finally {
            proxy.close();
            cleanUp();
        }
        if (!SKIPPED.isEmpty()) System.out.println("SKIPPED: " + String.join("; ", SKIPPED));
        if (!FAILED.isEmpty()) {
            System.out.println("FAILED: " + String.join("; ", FAILED));
            System.exit(1);
        }
        System.out.println("live edges passed; run " + RUN);
    }

    interface Case {
        void run() throws Exception;
    }

    private static void run(String name, Case c) {
        if (!only.isEmpty() && only.stream().noneMatch(name::contains)) return;
        go(name, c);
    }

    private static void go(String name, Case c) {
        long began = System.nanoTime();
        try {
            proxy.reset();
            c.run();
            System.out.printf(Locale.ROOT, "ok   %s (%.1f s)%n", name, (System.nanoTime() - began) / 1e9);
        } catch (Throwable e) {
            FAILED.add(name + ": " + e);
            System.out.printf(Locale.ROOT, "FAIL %s (%.1f s): %s%n", name, (System.nanoTime() - began) / 1e9, e);
            e.printStackTrace(System.out);
        } finally {
            proxy.reset();
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static Heaven client() {
        return Heaven.builder().apiKey(System.getenv("HEAVEN_API_KEY")).baseUrl(proxy.url()).build();
    }

    private static SandboxOptions options() {
        return new SandboxOptions().size(SIZE).stopAfterSeconds(900).labels(Map.of("edge", RUN));
    }

    private static String state(String id) {
        return direct.sandboxes().get(id).state();
    }

    // ---- Waits

    private static void outageAfterCreate() {
        // Heaven is away for 8 seconds right after it accepted the sandbox.
        proxy.after = r -> {
            if (r.is("POST", "/v2/sandboxes")) proxy.away(Duration.ofSeconds(8));
        };
        var box = client().sandboxes().create(options());
        try {
            check(box.state().equals("running"), "the sandbox is " + box.state());
            check(proxy.count(r -> r.is("POST", "/v2/sandboxes")) == 1, "a second create was sent");
            check(proxy.count(r -> r.method.equals("DELETE")) == 0, "a delete was sent");
            check(proxy.refused.get() > 3, "the outage was not seen: " + proxy.refused.get());
            check(box.exec("true").exitCode() == 0, "the sandbox does not run commands");
        } finally {
            box.delete();
        }
    }

    private static void waitEndsDuringOutage() {
        // Reads fail for a minute. Deletes go through. The caller waits 4 seconds.
        proxy.covers = r -> r.method.equals("GET");
        proxy.after = r -> {
            if (r.is("POST", "/v2/sandboxes")) proxy.away(Duration.ofMinutes(1));
        };
        String id = null;
        try {
            client().sandboxes().create(options().timeout(Duration.ofSeconds(4)));
            check(false, "the wait did not end");
        } catch (SandboxTimeoutException e) {
            id = e.sandbox().id();
            check(e.getMessage().contains("so it was deleted"), e.getMessage());
        }
        check(proxy.count(r -> r.is("POST", "/v2/sandboxes")) == 1, "a second create was sent");
        check(proxy.count(r -> r.method.equals("DELETE")) == 1, "no delete was sent");
        proxy.reset();
        var gone = direct.sandboxes().get(id).waitFor();
        check(gone.state().equals("deleted"), "it is " + gone.state());
    }

    private static void interruptDuringWait() throws Exception {
        proxy.covers = r -> r.method.equals("GET");
        proxy.after = r -> {
            if (r.is("POST", "/v2/sandboxes")) proxy.away(Duration.ofMinutes(1));
        };
        var thrown = new AtomicReference<Throwable>();
        var flag = new AtomicReference<Boolean>();
        var thread = new Thread(() -> {
            try {
                client().sandboxes().create(options());
            } catch (Throwable e) {
                thrown.set(e);
            }
            flag.set(Thread.currentThread().isInterrupted());
        });
        thread.start();
        while (proxy.refused.get() < 2) Thread.sleep(50);
        thread.interrupt();
        thread.join();
        check(thrown.get() instanceof HeavenException e && e.code().equals("interrupted"), "it threw " + thrown.get());
        check(flag.get(), "the interrupt was lost");
        String id = proxy.created();
        check(proxy.count(r -> r.method.equals("DELETE")) == 1, "no delete was sent");
        proxy.reset();
        check(direct.sandboxes().get(id).waitFor().state().equals("deleted"), "the sandbox was left");
    }

    private static void detachedAndRepeated() {
        var api = client().sandboxes();
        String key = "edge-" + RUN + "-detached";
        // The answer to the create is lost after Heaven made the sandbox.
        proxy.lose = r -> r.is("POST", "/v2/sandboxes") && proxy.count(x -> x.is("POST", "/v2/sandboxes")) == 1;
        var labels = Map.of("edge", RUN, "case", "detached");
        var accepted = api.create(options().labels(labels).wait(false).idempotencyKey(key));
        check(proxy.count(r -> r.is("POST", "/v2/sandboxes")) == 2, "the lost answer was not asked for again");
        try {
            var again = api.create(options().labels(labels).wait(false).idempotencyKey(key));
            check(again.id().equals(accepted.id()) && again.run().equals(accepted.run()), "a repeated create made another sandbox");
            var box = api.getRun(accepted.run()).waitFor();
            check(box.state().equals("running"), "a detached sandbox is " + box.state());
            long made = direct.sandboxes().list(List.of("queued", "starting", "running", "stopped", "paused", "deleting", "deleted", "failed"),
                    labels).size();
            check(made == 1, made + " sandboxes for one key");
        } finally {
            accepted.delete();
        }
    }

    private static void startsDuringOutages() {
        var api = client().sandboxes();
        var box = api.create(options());
        Sandbox fork = null;
        try {
            box.writeFile("/work/kept", "kept".getBytes(StandardCharsets.UTF_8));
            box = box.stop();
            for (String action : List.of("start", "fork")) {
                proxy.reset();
                proxy.after = r -> {
                    if (r.method.equals("POST") && r.path.endsWith("/" + action)) proxy.away(Duration.ofSeconds(8));
                };
                Sandbox started = action.equals("start") ? box.start(new SandboxOptions().stopAfterSeconds(900))
                        : box.fork(new SandboxOptions().stopAfterSeconds(900));
                check(started.state().equals("running"), action + " left it " + started.state());
                check(proxy.count(r -> r.method.equals("POST")) == 1, action + " was sent " + proxy.count(r -> r.method.equals("POST")) + " times");
                check(proxy.refused.get() > 3, action + " saw no outage");
                check(new String(started.readFile("/work/kept"), StandardCharsets.UTF_8).equals("kept"), action + " lost the file");
                if (action.equals("start")) box = started.stop();
                else fork = started;
            }
            if (!SIZE.equals("nested")) {
                box = box.start(new SandboxOptions().stopAfterSeconds(900));
                var job = box.exec("sleep 600", new SandboxOptions().wait(false));
                box = box.pause();
                proxy.reset();
                proxy.after = r -> {
                    if (r.method.equals("POST") && r.path.endsWith("/resume")) proxy.away(Duration.ofSeconds(8));
                };
                box = box.resume();
                check(box.state().equals("running") && proxy.count(r -> r.method.equals("POST")) == 1, "resume did not outlast the outage");
                check(box.result(job.id()).state().equals("running"), "the program did not survive the pause");
            }
        } finally {
            if (fork != null) fork.delete();
            box.delete();
        }
    }

    // ---- Commands

    private static void commands() throws Exception {
        var api = client().sandboxes();
        var box = api.create(options());
        try {
            // Folder, variables, input as bytes, live output and the exit code.
            var live = new StringBuilder();
            var made = box.exec("mkdir -p /work/c && cd /work/c && cat - > in.bin; printf %s \"$WHO\"; pwd >&2; exit 3",
                    new SandboxOptions().env(Map.of("WHO", "edge")).stdin(new byte[] {-1, 0, 10}).onStdout(live::append));
            check(made.exitCode() == 3 && made.stdout().equals("edge") && made.stderr().equals("/work/c\n") && live.toString().equals("edge"),
                    "the command got something else: " + made.exitCode() + " " + made.stdout() + " " + made.stderr() + " " + live);
            check(java.util.Arrays.equals(box.readFile("/work/c/in.bin"), new byte[] {-1, 0, 10}), "the input changed");
            var here = box.exec("pwd", new SandboxOptions().cwd("/work/c"));
            check(here.stdout().equals("/work/c\n"), "cwd was ignored: " + here.stdout());

            // A lost answer to the request that starts a command runs it once.
            proxy.reset();
            String key = "edge-" + RUN + "-once";
            proxy.lose = r -> r.method.equals("POST") && r.path.endsWith("/exec") && proxy.count(x -> x.path.endsWith("/exec")) == 1;
            var once = box.exec("echo ran >> /work/once; sleep 2", new SandboxOptions().idempotencyKey(key));
            proxy.reset();
            check(once.exitCode() == 0 && once.id().equals(key), "the command did not end with its key");
            check(box.exec("wc -l < /work/once").stdout().trim().equals("1"), "the command ran more than once");

            // Live output outlasts 8 seconds without Heaven, with nothing missing or doubled.
            proxy.reset();
            proxy.after = r -> {
                if (r.path.endsWith("/logs") && proxy.count(x -> x.path.endsWith("/logs")) == 3) proxy.away(Duration.ofSeconds(8));
            };
            var lines = new StringBuilder();
            var counted = box.exec("for i in $(seq 1 15); do echo $i; sleep 1; done", new SandboxOptions().onStdout(lines::append));
            var expected = new StringBuilder();
            for (int i = 1; i <= 15; i++) expected.append(i).append('\n');
            check(proxy.refused.get() > 3, "the outage was not seen");
            check(lines.toString().equals(expected.toString()) && counted.stdout().equals(expected.toString()), "live output was " + lines);
            proxy.reset();

            // A stream of a detached command through lost answers.
            var random = new Random(7);
            proxy.lose = r -> r.path.endsWith("/logs") && random.nextInt(3) == 0;
            var detached = box.exec("for i in $(seq 1 40); do printf 'line %03d\\n' $i; sleep 0.1; done", new SandboxOptions().wait(false));
            var streamed = new StringBuilder();
            detached.stream(chunk -> streamed.append(chunk.stdout()));
            proxy.reset();
            var all = new StringBuilder();
            for (int i = 1; i <= 40; i++) all.append(String.format(Locale.ROOT, "line %03d\n", i));
            check(streamed.toString().equals(all.toString()), "the stream had " + streamed.length() + " characters");
            check(detached.waitFor().exitCode() == 0, "the detached command failed");

            // Output beyond one answer is read whole, up to what Heaven keeps.
            var three = box.exec("head -c 3000000 /dev/zero | tr '\\0' a");
            check(three.stdout().length() == 3_000_000 && !three.truncated(), "3 MB came back as " + three.stdout().length() + " " + three.truncated());
            var ten = box.exec("head -c 10000000 /dev/zero | tr '\\0' b; echo; echo end");
            check(ten.truncated() && ten.stdoutRaw().length <= 8 << 20 && ten.stdout().endsWith("end\n"),
                    "10 MB came back as " + ten.stdoutRaw().length + " truncated=" + ten.truncated());

            // Cancel, forced and not.
            var forced = box.exec("sleep 600", new SandboxOptions().wait(false)).cancel(new SandboxOptions().force(true));
            check(forced.state().equals("cancelled"), "a forced cancel left " + forced.state());
            long began = System.nanoTime();
            var polite = box.exec("sleep 600", new SandboxOptions().wait(false)).cancel();
            check(polite.state().equals("cancelled") && System.nanoTime() - began < TimeUnit.SECONDS.toNanos(30), "a cancel left " + polite.state());
            var stubborn = box.exec("trap '' TERM; sleep 600", new SandboxOptions().wait(false));
            began = System.nanoTime();
            check(stubborn.cancel().state().equals("cancelled"), "a command that ignores TERM was not killed");
            double took = (System.nanoTime() - began) / 1e9;
            check(took >= 5, "TERM was not given time: " + took + " s");

            // A command that the wait gives up on keeps running.
            try {
                box.exec("sleep 5; echo late", new SandboxOptions().timeout(Duration.ofSeconds(1)).onStdout(x -> {}));
                check(false, "the wait did not end");
            } catch (SandboxTimeoutException e) {
                check(e.command().waitFor().stdout().equals("late\n"), "the command did not go on");
            }
        } finally {
            box.delete();
        }
    }

    /**
     * A reboot inside the sandbox: its run and charge go on, its programs
     * end and its files stay, and every read says when. A site from before
     * restarted_at never says, and the SDK then reads null.
     */
    private static void restarts() throws Exception {
        var api = client().sandboxes();
        var box = api.create(options().labels(Map.of("edge", RUN, "case", "restart")));
        try {
            check(box.restartedAt() == null && box.reason() == null, "a new sandbox restarted: " + box.status());
            if (!SIZE.equals("nested")) {
                box = box.pause().resume();
                check(box.restartedAt() == null && box.reason() == null, "a resume showed as a restart: " + box.status());
            }
            if (!box.status().containsKey("restarted_at")) {
                System.out.println("     this site does not say when a sandbox restarts, and restartedAt() is null");
                return;
            }
            box.writeFile("/work/kept", "kept".getBytes(StandardCharsets.UTF_8));
            var running = box.exec("sleep 600", new SandboxOptions().wait(false));
            long costBefore = cost(direct.sandboxes().get(box.id()));
            var before = Instant.now().minusSeconds(5);
            proxy.reset();
            box.exec("sync; (sleep 1; reboot) > /dev/null 2>&1 &");
            Sandbox seen = box;
            for (int i = 0; i < 180 && seen.restartedAt() == null; i++) {
                Thread.sleep(1000);
                seen = api.get(box.id());
            }
            check(seen.restartedAt() != null, "no read said that it restarted");
            var at = Instant.parse(seen.restartedAt());
            check(at.isAfter(before) && at.isBefore(Instant.now().plusSeconds(5)), "it restarted at " + at);
            check(seen.state().equals("running") && "restarted_inside".equals(reason(seen)) && seen.run().equals(box.run()),
                    "after the restart it is " + seen.state() + " " + seen.reason() + " in run " + seen.run());
            check(proxy.count(r -> !r.method.equals("GET")) == 1, "a read sent a change");
            // Every read says it: by run and in the list.
            check(at.equals(Instant.parse(api.getRun(box.run()).restartedAt())), "a read by run says otherwise");
            var listed = api.list(null, Map.of("edge", RUN, "case", "restart"));
            check(listed.size() == 1 && at.equals(Instant.parse(listed.get(0).restartedAt())), "the list says otherwise");
            // It runs commands again. The program from before has ended, and the file stayed.
            SandboxJob after = null;
            for (int i = 0; i < 90 && after == null; i++) {
                try {
                    after = seen.exec("cat /work/kept", new SandboxOptions().timeout(Duration.ofSeconds(20)));
                } catch (HeavenException e) {
                    Thread.sleep(1000);
                }
            }
            check(after != null && after.stdout().equals("kept"), "after the restart the file is " + (after == null ? null : after.stdout()));
            var ended = box.result(running.id());
            for (int i = 0; i < 30 && ended.state().equals("running"); i++) {
                Thread.sleep(1000);
                ended = box.result(running.id());
            }
            check(!ended.state().equals("running"), "a program from before the restart still runs: " + ended.state());
            System.out.println("     restarted at " + at + "; the command from before ended as " + ended.state());
            check(cost(direct.sandboxes().get(box.id())) >= costBefore, "the cost went down after the restart");
            // The next run begins without one.
            box = seen.stop().start(new SandboxOptions().stopAfterSeconds(900));
            check(box.restartedAt() == null && !"restarted_inside".equals(reason(box)), "a new run still says it restarted: " + box.status());
        } finally {
            box.delete();
        }
    }

    // ---- Folders

    /** Everything below a folder: links by where they lead, files by mode, content and time. */
    private static Map<String, String> tree(Path folder) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (var all = Files.walk(folder)) {
            for (Path path : all.skip(1).toList()) {
                String name = folder.relativize(path).toString();
                if (Files.isSymbolicLink(path)) {
                    out.put(name, "-> " + Files.readSymbolicLink(path));
                    continue;
                }
                String mode = PosixFilePermissions.toString(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS));
                Instant time = Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toInstant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
                String content = Files.isRegularFile(path) ? sha256(Files.readAllBytes(path)) : "/";
                out.put(name, mode + " " + content + " " + time);
            }
        }
        return out;
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path sample(Path at) throws IOException {
        Path source = Files.createDirectories(at);
        String deep = "n".repeat(120);
        Files.createDirectories(source.resolve(deep).resolve("é ü"));
        Path text = source.resolve(deep).resolve("é ü").resolve("ß.txt");
        Files.writeString(text, "deep\n");
        Files.setPosixFilePermissions(text, PosixFilePermissions.fromString("rw-r--r--"));
        Path run = source.resolve("run.sh");
        Files.writeString(run, "#!/bin/sh\necho hi\n");
        Files.setPosixFilePermissions(run, PosixFilePermissions.fromString("rwxr-x---"));
        var big = new byte[2_500_000];
        new Random(1).nextBytes(big);
        Files.write(source.resolve("big.bin"), big);
        Files.setLastModifiedTime(source.resolve("big.bin"), FileTime.from(Instant.ofEpochSecond(1_700_000_000, 123_456_000)));
        Files.createFile(source.resolve("old"));
        Files.setLastModifiedTime(source.resolve("old"), FileTime.from(Instant.ofEpochSecond(-86400)));
        Files.setLastModifiedTime(run, FileTime.from(Instant.ofEpochSecond(1_600_000_000)));
        Files.createSymbolicLink(source.resolve("passwd"), Path.of("/etc/passwd"));
        Files.createSymbolicLink(source.resolve("up"), Path.of("../../.."));
        Files.createDirectory(source.resolve("locked"));
        Files.setPosixFilePermissions(source.resolve("locked"), PosixFilePermissions.fromString("r-x------"));
        return source;
    }

    private static void folders(Path scratch) throws Exception {
        var api = client().sandboxes();
        var box = api.create(options());
        try {
            Path source = sample(scratch.resolve("source"));
            var sent = box.upload(source, "app");
            check(sent.equals(new SandboxCopy(6, List.of(), List.of())), "upload: " + sent);
            var listed = box.exec("cd /work/app && find . -printf '%p %m %y %l\\n' | sort").stdout();
            check(listed.contains("./run.sh 750 f") && listed.contains("./passwd 777 l /etc/passwd") && listed.contains("./locked 500 d")
                    && listed.contains("/é ü/ß.txt 644 f"), "the sandbox has " + listed);
            Path back = scratch.resolve("back");
            var got = box.download("app", back);
            check(got.equals(new SandboxCopy(6, List.of(), List.of())), "download: " + got);
            check(tree(back).equals(tree(source)), "the folder came back changed:\n" + tree(back) + "\n" + tree(source));

            // Every second answer is lost after the sandbox acted on it.
            var lost = new AtomicInteger();
            proxy.lose = r -> r.path.endsWith("/transfer") && lost.incrementAndGet() % 2 == 0;
            box.upload(source, "lost");
            Path lostBack = scratch.resolve("lost-back");
            box.download("lost", lostBack);
            check(tree(lostBack).equals(tree(source)), "lost answers changed the folder");
            check(lost.get() > 8, "few answers were lost: " + lost.get());
            proxy.reset();

            // Heaven is away for 8 seconds from the first answer to a chunk,
            // longer than the retries of a request that is not part of a copy.
            awayAfterFirstChunk();
            box.upload(source, "away");
            check(proxy.refused.get() > 3, "the outage was not seen during the upload: " + proxy.refused.get());
            proxy.reset();
            awayAfterFirstChunk();
            Path awayBack = scratch.resolve("away-back");
            box.download("away", awayBack);
            check(proxy.refused.get() > 3, "the outage was not seen during the download: " + proxy.refused.get());
            check(tree(awayBack).equals(tree(source)), "an outage changed the folder");
            proxy.reset();
        } finally {
            box.delete();
        }

        // What a sandbox can put in a folder: links out of it, a pipe, a name that is not UTF-8.
        box = api.create(options());
        try {
            box.exec("mkdir -p /work/odd/sub && cd /work/odd && ln -s /etc/shadow shadow && ln -s ../../../../.. sub/up"
                    + " && echo x > sub/file && mkfifo pipe");
            Path target = Files.createDirectories(scratch.resolve("odd"));
            Path outside = Files.createDirectories(scratch.resolve("outside"));
            Files.writeString(outside.resolve("kept"), "kept");
            // A link of this computer's where the copy has a folder is replaced, not followed.
            Files.createSymbolicLink(target.resolve("sub"), Path.of("../outside"));
            var before = tree(outside);
            var got = box.download("odd", target);
            check(got.files() == 3 && got.skipped().equals(List.of("pipe")), "download: " + got);
            check(tree(outside).equals(before), "something was written through a link");
            check(Files.isDirectory(target.resolve("sub"), LinkOption.NOFOLLOW_LINKS), "the link stayed");
            check(Files.readSymbolicLink(target.resolve("shadow")).toString().equals("/etc/shadow"), "a link was followed");

            box.exec("mkdir -p /work/bad && touch /work/bad/$(printf 'a\\377b')");
            Path bad = scratch.resolve("bad");
            try {
                box.download("bad", bad);
                check(false, "a name that is not UTF-8 arrived");
            } catch (HeavenException e) {
                check(!Files.exists(bad), "a refused copy left " + bad);
                System.out.println("     a name that is not UTF-8: " + e.code() + ": " + e.getMessage());
            }
            try (var names = Files.list(scratch)) {
                check(names.noneMatch(p -> p.getFileName().toString().startsWith(".heaven-")), "a staged copy was left");
            }
        } finally {
            box.delete();
        }
    }

    private static void awayAfterFirstChunk() {
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        proxy.after = r -> {
            if ("chunk".equals(r.step()) && first.getAndSet(false)) proxy.away(Duration.ofSeconds(8));
        };
    }

    private static void interruptedFolders(Path scratch) throws Exception {
        var api = client().sandboxes();
        var box = api.create(options());
        try {
            Path big = Files.createDirectories(scratch.resolve("big"));
            var data = new byte[40 << 20];
            new Random(2).nextBytes(data);
            Files.write(big.resolve("random.bin"), data);
            // Interrupt the upload while Heaven holds its third chunk.
            var thrown = interrupt(() -> box.upload(big, "interrupted"), 3);
            check(thrown instanceof HeavenException e && e.code().equals("interrupted"), "it threw " + thrown);
            check(proxy.count(r -> "abort".equals(r.step())) == 1, "no abort was sent");
            check(proxy.count(r -> "commit".equals(r.step())) == 0, "a commit was sent");
            proxy.reset();
            check(box.exec("test -e /work/interrupted").exitCode() == 1, "an interrupted upload changed the sandbox");

            box.upload(big, "whole");
            proxy.reset();
            Path target = Files.createDirectories(scratch.resolve("partial"));
            Files.writeString(target.resolve("mine"), "stays");
            var before = tree(scratch);
            thrown = interrupt(() -> box.download("whole", target), 6);
            check(thrown instanceof HeavenException e && e.code().equals("interrupted"), "it threw " + thrown);
            check(proxy.count(r -> "abort".equals(r.step())) == 1, "no abort was sent");
            proxy.reset();
            check(tree(scratch).equals(before), "an interrupted download changed this computer");

            // The sandbox has room for the next copies, more than the eight
            // places that a guest has, in both directions.
            Path small = Files.createDirectories(scratch.resolve("small"));
            Files.writeString(small.resolve("a"), "a");
            for (int i = 0; i < 10; i++) {
                box.upload(small, "after-" + i);
                var back = box.download("after-" + i, scratch.resolve("after-back-" + i));
                check(back.files() == 1 && Files.readString(scratch.resolve("after-back-" + i).resolve("a")).equals("a"), "copy " + i + " came back as " + back);
            }
            check(box.exec("ls /work | grep -c after-").stdout().trim().equals("10"), "the copies after the interrupt did not all arrive");
        } finally {
            box.delete();
        }
    }

    /** Run {@code copy}, interrupt it while Heaven holds a chunk from number {@code at} on, and return what it threw. */
    private static Throwable interrupt(Case copy, int at) throws Exception {
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        proxy.hold = r -> {
            if ("chunk".equals(r.step()) && held.getCount() > 0 && proxy.count(x -> "chunk".equals(x.step())) >= at) {
                held.countDown();
                return release;
            }
            return null;
        };
        var thrown = new AtomicReference<Throwable>();
        var flag = new AtomicReference<Boolean>();
        var thread = new Thread(() -> {
            try {
                copy.run();
            } catch (Throwable e) {
                thrown.set(e);
            }
            flag.set(Thread.currentThread().isInterrupted());
        });
        thread.start();
        while (!held.await(100, TimeUnit.MILLISECONDS)) {
            if (!thread.isAlive()) {
                release.countDown();
                throw new AssertionError("the copy ended before chunk " + at + ": " + thrown.get(), thrown.get());
            }
        }
        long began = System.nanoTime();
        thread.interrupt();
        thread.join();
        double took = (System.nanoTime() - began) / 1e9;
        release.countDown();
        check(flag.get(), "the interrupt was lost");
        // The copy ends at once. Only its abort may take up to 5 seconds.
        check(took < 6, "the interrupted copy took " + took + " s to end");
        System.out.printf(Locale.ROOT, "     an interrupted copy ended in %.2f s%n", took);
        return thrown.get();
    }

    // ---- Copies on a guest that frees a place when a copy ends

    private static void manyCopies(Path scratch) throws Exception {
        var api = client().sandboxes();
        var box = api.create(options());
        try {
            Path small = Files.createDirectories(scratch.resolve("many"));
            Files.writeString(small.resolve("a"), "a\n");
            Files.createDirectories(small.resolve("sub"));
            Files.writeString(small.resolve("sub").resolve("b"), "b\n");
            var two = new SandboxCopy(2, List.of(), List.of());
            // An earlier guest kept each finished copy in one of its eight places
            // for ten minutes, so the ninth in a row was refused.
            for (int i = 0; i < 20; i++) {
                var sent = box.upload(small, "many/" + i);
                check(sent.equals(two), "upload " + (i + 1) + " of 20: " + sent);
            }
            for (int i = 0; i < 20; i++) {
                Path back = scratch.resolve("many-back").resolve(Integer.toString(i));
                var got = box.download("many/" + i, back);
                check(got.equals(two) && tree(back).equals(tree(small)), "download " + (i + 1) + " of 20: " + got);
            }

            // The final answer to an upload is lost after the sandbox put the
            // files in place. A file changed since then shows whether the
            // repeated commit wrote them again.
            String id = box.id();
            var changed = new java.util.concurrent.atomic.AtomicBoolean();
            proxy.after = r -> {
                if (r.done("commit", "unpack") && !changed.getAndSet(true)) {
                    direct.sandboxes().get(id).exec("echo changed > /work/final/a");
                }
            };
            proxy.lose = r -> r.done("commit", "unpack") && proxy.count(x -> x.done("commit", "unpack")) == 1;
            var sent = box.upload(small, "final");
            check(sent.equals(two), "the upload whose final answer was lost: " + sent);
            check(changed.get() && proxy.count(r -> "commit".equals(r.step())) >= 2, "the lost commit was not sent again");
            check(new String(box.readFile("/work/final/a"), StandardCharsets.UTF_8).equals("changed\n"), "a repeated commit wrote the files again");
            proxy.reset();

            // The final answer to a download is lost. Nothing here is written twice either.
            proxy.lose = r -> r.done("commit", "pack") && proxy.count(x -> x.done("commit", "pack")) == 1;
            Path finalBack = scratch.resolve("final-back");
            var got = box.download("final", finalBack);
            check(got.equals(two) && proxy.count(r -> "commit".equals(r.step())) >= 2, "the download whose final answer was lost: " + got);
            check(Files.readString(finalBack.resolve("a")).equals("changed\n") && Files.readString(finalBack.resolve("sub/b")).equals("b\n"),
                    "the download came back changed");
            proxy.reset();

            // And there is still room.
            box.upload(small, "last");
            check(box.download("last", scratch.resolve("last-back")).equals(two), "a copy after the lost answers failed");
        } finally {
            box.delete();
        }
    }

    /**
     * A folder as the sandbox's own Go code packs it: names split between
     * the USTAR prefix and name fields, names of exactly 100 bytes, PAX names,
     * the same file name under two long paths, whole and fractional times and
     * links. The tree is that of go-folder.tar.gz in the TypeScript SDK.
     */
    private static void packedBySandbox(Path scratch) throws Exception {
        var api = client().sandboxes();
        var box = api.create(options());
        String a = "a".repeat(60) + "/" + "b".repeat(60), c = "c".repeat(60) + "/" + "d".repeat(60);
        String g = "g".repeat(100) + "/" + "h".repeat(100), j = "j".repeat(90);
        Map<String, String> packed = new TreeMap<>();
        packed.put(a.substring(0, 60), "755/");
        packed.put(a, "755/");
        packed.put(a + "/" + "e".repeat(99), "644 long name part");
        packed.put(a + "/link", "-> same.txt");
        packed.put(a + "/same.txt", "644 under a");
        packed.put(c.substring(0, 60), "755/");
        packed.put(c, "755/");
        packed.put(c + "/same.txt", "755 under c");
        packed.put("f".repeat(100), "644 exactly 100");
        packed.put(g.substring(0, 100), "755/");
        packed.put(g, "755/");
        packed.put(g + "/" + "i".repeat(60), "644 pax long");
        packed.put(j, "755/");
        packed.put(j + "/éééééé.txt", "644 pax unicode");
        packed.put("longlink", "-> ../" + "k".repeat(120));
        packed.put("short.txt", "644 short");
        packed.put("sub", "755/");
        packed.put("sub/precise.txt", "600 precise");
        String make = """
                import os
                os.makedirs("/work/packed")
                os.chdir("/work/packed")
                tree = %s
                for name, what in sorted(tree.items()):
                    if what.endswith("/"):
                        os.makedirs(name, exist_ok=True)
                        os.chmod(name, 0o755)
                    elif what.startswith("-> "):
                        os.symlink(what[3:], name)
                    else:
                        mode, text = what.split(" ", 1)
                        with open(name, "w") as f:
                            f.write(text)
                        os.chmod(name, int(mode, 8))
                whole = 1_700_000_000 * 10**9
                for name in sorted(tree, key=len, reverse=True) + ["."]:
                    at = whole + (123_456_000 if name == "sub/precise.txt" else 0)
                    os.utime(name, ns=(at, at), follow_symlinks=False)
                """.formatted(python(packed));
        try {
            var made = box.exec("python3 -", new SandboxOptions().stdin(make));
            check(made.exitCode() == 0, "the tree was not made: " + made.stderr());
            var ten = new SandboxCopy(10, List.of(), List.of());
            Path first = scratch.resolve("packed");
            var got = box.download("packed", first);
            check(got.equals(ten), "download: " + got);
            check(shape(first).equals(packed), "the folder came back changed:\n" + shape(first) + "\n" + packed);
            var whole = Instant.ofEpochSecond(1_700_000_000);
            for (String name : List.of(a, a + "/same.txt", c + "/same.txt", g + "/" + "i".repeat(60), "f".repeat(100), "short.txt")) {
                var time = Files.getLastModifiedTime(first.resolve(name), LinkOption.NOFOLLOW_LINKS).toInstant();
                check(time.equals(whole), name + " has the time " + time);
            }
            var precise = Files.getLastModifiedTime(first.resolve("sub/precise.txt")).toInstant();
            check(precise.equals(whole.plusNanos(123_456_000)), "sub/precise.txt has the time " + precise);

            // And back: what this SDK sends unpacks to the same tree. A link
            // takes the time it is made, in the sandbox as in every SDK.
            check(box.upload(first, "again").equals(ten), "the upload of what came back failed");
            String list = "find . -mindepth 1 \\( -type l -printf '%p %m %y %l\\n' \\) -o -printf '%p %m %y %T@\\n' | LC_ALL=C sort";
            var there = box.exec("cd /work/packed && " + list).stdout();
            var back = box.exec("cd /work/again && " + list).stdout();
            check(there.equals(back), "the upload changed the folder:\n" + there + "\n" + back);
            Path second = scratch.resolve("packed-again");
            check(box.download("again", second).equals(ten) && shape(second).equals(packed), "the second download changed the folder");
        } finally {
            box.delete();
        }
    }

    /** A Python literal of a map of text. */
    private static String python(Map<String, String> map) {
        var out = new StringBuilder("{");
        map.forEach((k, v) -> out.append(quoted(k)).append(": ").append(quoted(v)).append(", "));
        return out.append("}").toString();
    }

    private static String quoted(String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /** Everything below a folder: links by where they lead, files by mode and text. */
    private static Map<String, String> shape(Path folder) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (var all = Files.walk(folder)) {
            for (Path path : all.skip(1).toList()) {
                String name = folder.relativize(path).toString();
                if (Files.isSymbolicLink(path)) {
                    out.put(name, "-> " + Files.readSymbolicLink(path));
                    continue;
                }
                int mode = 0;
                for (var p : Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)) mode |= 0400 >> p.ordinal();
                out.put(name, Integer.toOctalString(mode) + (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ? " " + Files.readString(path) : "/"));
            }
        }
        return out;
    }

    // ---- Items 15 and 16: a site that has them must take them

    private static final List<String> ALL = List.of("queued", "starting", "running", "stopped", "paused", "deleting", "deleted", "failed");

    /** Sandboxes with these labels in any state, deleted ones too. */
    private static long count(Map<String, String> labels) {
        return direct.sandboxes().list(ALL, labels).size();
    }

    private static String sent(Seen r) {
        return new String(r.body, StandardCharsets.UTF_8);
    }

    private static Instant time(Sandbox box, String field) {
        Object at = box.status().get(field);
        return at == null ? null : Instant.parse((String) at);
    }

    /** What this run has cost so far, in millionths of a dollar. */
    private static long cost(Sandbox box) {
        if (!(box.status().get("cost") instanceof Map<?, ?> cost)) return 0;
        return ((Number) cost.get("so_far_micros")).longValue();
    }

    private static String reason(Sandbox box) {
        return box.reason() == null ? null : box.reason().code();
    }

    private static void queueDeadlines() {
        var api = client().sandboxes();
        // Heaven shows the deadline that it keeps.
        var accepted = api.create(options().queueTimeoutSeconds(600).wait(false));
        try {
            check(sent(proxy.seen.get(0)).contains("\"queue_timeout_seconds\":600"), "the create did not send queue_timeout_seconds");
            var queued = time(accepted, "queued_at");
            var expires = time(accepted, "queue_expires_at");
            if (accepted.state().equals("queued")) {
                check(queued != null && expires != null && Math.abs(Duration.between(queued, expires).toSeconds() - 600) <= 1,
                        "a queued create gives up at " + expires + ", queued at " + queued);
            }
            System.out.println("     create: " + accepted.state() + ", queued at " + queued + ", gives up at " + expires);
            var box = api.getRun(accepted.run()).waitFor();
            check(box.state().equals("running"), "the create is " + box.state());
            check(time(box, "queue_expires_at") == null, "a sandbox that runs still has a queue deadline");

            // The other starts take it too, and run as any other.
            var wait = new SandboxOptions().queueTimeoutSeconds(600).stopAfterSeconds(900);
            box = box.stop();
            proxy.reset();
            box = box.start(wait);
            check(box.state().equals("running") && sent(proxy.seen.get(0)).contains("\"queue_timeout_seconds\":600"), "start: " + box.state());
            if (!SIZE.equals("nested")) {
                box = box.pause();
                proxy.reset();
                box = box.resume(new SandboxOptions().queueTimeoutSeconds(600));
                check(box.state().equals("running") && sent(proxy.seen.get(0)).contains("\"queue_timeout_seconds\":600"), "resume: " + box.state());
            }
            box = box.stop();
            proxy.reset();
            var fork = box.fork(new SandboxOptions().queueTimeoutSeconds(600).stopAfterSeconds(900).labels(Map.of("edge", RUN)));
            check(fork.state().equals("running") && sent(proxy.seen.get(0)).contains("\"queue_timeout_seconds\":600"), "fork: " + fork.state());
            fork.delete();

            // Out of range: refused before anything starts, and not sent again.
            for (long seconds : new long[] {0, 86401}) {
                proxy.reset();
                var labels = Map.of("edge", RUN, "case", "range-" + seconds);
                try {
                    api.create(options().labels(labels).queueTimeoutSeconds(seconds));
                    check(false, seconds + " was taken");
                } catch (HeavenException e) {
                    check(e.status() != null && e.status() == 400 && "queue_timeout_seconds".equals(e.field()), seconds + ": " + e);
                }
                check(proxy.count(r -> r.method.equals("POST")) == 1 && count(labels) == 0, seconds + " was sent again or left a sandbox");
                Sandbox stopped = box;
                try {
                    stopped.start(new SandboxOptions().queueTimeoutSeconds(seconds));
                    check(false, seconds + " was taken by start");
                } catch (HeavenException e) {
                    check(e.status() != null && e.status() == 400 && "queue_timeout_seconds".equals(e.field()), "start " + seconds + ": " + e);
                }
            }
            check(state(box.id()).equals("stopped"), "a refused start changed the sandbox");
            box.delete();

            // A lost answer: the SDK asks again with the same key and gets the same sandbox.
            proxy.reset();
            String key = "edge-" + RUN + "-queue";
            var labels = Map.of("edge", RUN, "case", "lost-queue");
            proxy.lose = r -> r.is("POST", "/v2/sandboxes") && proxy.count(x -> x.is("POST", "/v2/sandboxes")) == 1;
            var lost = api.create(options().labels(labels).queueTimeoutSeconds(120).idempotencyKey(key));
            check(lost.state().equals("running") && proxy.count(r -> r.is("POST", "/v2/sandboxes")) == 2, "the lost answer was not asked for again");
            proxy.reset();
            // A repeat that sends what is left of the deadline is the same request.
            var again = api.create(options().labels(labels).queueTimeoutSeconds(60).idempotencyKey(key));
            check(again.id().equals(lost.id()) && again.run().equals(lost.run()), "a repeat made another sandbox");
            check(count(labels) == 1, count(labels) + " sandboxes for one key");
            lost.delete();
        } finally {
            accepted.delete();
        }
    }

    private static void forkLabels() {
        var api = client().sandboxes();
        var mine = Map.of("edge", RUN, "team", "web", "case", "parent");
        var parent = api.create(options().labels(mine)).stop();
        List<Sandbox> made = new ArrayList<>();
        var fork = new SandboxOptions().stopAfterSeconds(900);
        try {
            // A complete set: these and only these.
            var asked = Map.of("edge", RUN, "team", "api", "copy", "full");
            var full = parent.fork(new SandboxOptions().stopAfterSeconds(900).labels(asked));
            made.add(full);
            check(full.labels().equals(asked) && direct.sandboxes().get(full.id()).labels().equals(asked), "a fork has " + full.labels());
            // An empty set and none at all both give none.
            var none = parent.fork(new SandboxOptions().stopAfterSeconds(900).labels(Map.of()));
            made.add(none);
            check(none.labels().isEmpty() && proxy.count(r -> r.path.endsWith("/fork") && sent(r).contains("\"labels\":{}")) == 1,
                    "an empty set gave " + none.labels());
            var omitted = parent.fork(fork);
            made.add(omitted);
            check(omitted.labels().isEmpty(), "a fork without labels has " + omitted.labels());

            // A lost answer to a fork with labels: one fork, with the labels.
            proxy.reset();
            String key = "edge-" + RUN + "-fork";
            var lostLabels = Map.of("edge", RUN, "copy", "lost");
            proxy.lose = r -> r.path.endsWith("/fork") && proxy.count(x -> x.path.endsWith("/fork")) == 1;
            var lost = parent.fork(new SandboxOptions().stopAfterSeconds(900).labels(lostLabels).idempotencyKey(key));
            made.add(lost);
            check(proxy.count(r -> r.path.endsWith("/fork")) == 2 && lost.labels().equals(lostLabels), "the lost fork: " + lost.labels());
            proxy.reset();
            var again = parent.fork(new SandboxOptions().stopAfterSeconds(900).labels(lostLabels).idempotencyKey(key));
            check(again.id().equals(lost.id()), "a repeated fork made another sandbox");
            check(count(lostLabels) == 1, count(lostLabels) + " forks for one key");

            // A cleanup by label finds the forks that were given them, and only those.
            var found = direct.sandboxes().list(null, Map.of("edge", RUN)).stream().map(Sandbox::id).toList();
            check(found.contains(full.id()) && found.contains(lost.id()) && !found.contains(none.id()) && !found.contains(omitted.id()),
                    "a cleanup by label finds " + found);
            check(direct.sandboxes().list(null, Map.of("edge", RUN, "team", "api")).stream().map(Sandbox::id).toList().equals(List.of(full.id())),
                    "team:api finds more than the fork");
            // The original never changes.
            var now = direct.sandboxes().get(parent.id());
            check(now.labels().equals(mine) && now.state().equals("stopped"), "the original is now " + now.state() + " " + now.labels());
        } finally {
            for (var box : made) box.delete();
            parent.delete();
        }
    }

    private static void copiedLabels() {
        var api = client().sandboxes();
        var mine = Map.of("edge", RUN, "team", "web", "stage", "dev", "case", "copied");
        var parent = api.create(options().labels(mine)).stop();
        List<Sandbox> made = new ArrayList<>();
        try {
            var all = parent.fork(new SandboxOptions().stopAfterSeconds(900).copyLabels(true));
            made.add(all);
            check(all.labels().equals(mine) && proxy.count(r -> r.path.endsWith("/fork") && sent(r).contains("\"copy_labels\":true")) == 1,
                    "a copy has " + all.labels());
            // A value sets one, and "" leaves one out.
            var changed = parent.fork(new SandboxOptions().stopAfterSeconds(900).copyLabels(true).labels(Map.of("stage", "review", "team", "")));
            made.add(changed);
            check(changed.labels().equals(Map.of("edge", RUN, "stage", "review", "case", "copied")), "a changed copy has " + changed.labels());
            check(direct.sandboxes().get(changed.id()).labels().equals(changed.labels()), "Heaven keeps other labels than it answered");

            // A lost answer: the same request with the same key finds the same fork and labels.
            proxy.reset();
            String key = "edge-" + RUN + "-copy";
            var changes = Map.of("stage", "lost");
            proxy.lose = r -> r.path.endsWith("/fork") && proxy.count(x -> x.path.endsWith("/fork")) == 1;
            var lost = parent.fork(new SandboxOptions().stopAfterSeconds(900).copyLabels(true).labels(changes).idempotencyKey(key));
            made.add(lost);
            var forks = proxy.seen.stream().filter(r -> r.path.endsWith("/fork")).toList();
            check(forks.size() == 2 && java.util.Arrays.equals(forks.get(0).body, forks.get(1).body), "the lost fork was not asked for again as it was");
            var expected = Map.of("edge", RUN, "team", "web", "stage", "lost", "case", "copied");
            check(lost.labels().equals(expected), "the lost fork has " + lost.labels());
            proxy.reset();
            var again = parent.fork(new SandboxOptions().stopAfterSeconds(900).copyLabels(true).labels(changes).idempotencyKey(key));
            check(again.id().equals(lost.id()) && again.run().equals(lost.run()) && again.labels().equals(expected), "a repeat found another fork");
            check(count(Map.of("edge", RUN, "stage", "lost")) == 1, "one key made more than one fork");

            // A cleanup by label finds the copies, and the original is unchanged.
            var found = direct.sandboxes().list(null, Map.of("edge", RUN, "case", "copied")).stream().map(Sandbox::id).toList();
            check(found.containsAll(List.of(parent.id(), all.id(), changed.id(), lost.id())), "a cleanup by label finds " + found);
            check(direct.sandboxes().get(parent.id()).labels().equals(mine), "the original's labels changed");
        } finally {
            for (var box : made) box.delete();
            parent.delete();
        }
    }

    /** Run a start that must end in the queue, and return the sandbox as it ended. */
    private static Sandbox expires(java.util.function.Supplier<Sandbox> start, String state) {
        try {
            var box = start.get();
            throw new AssertionError("it started: " + box.state());
        } catch (SandboxFailedException e) {
            var box = e.sandbox();
            check(box.state().equals(state) && "queue_expired".equals(reason(box)), "it ended as " + box.state() + " " + box.reason());
            check(time(box, "started_at") == null && cost(box) == 0, "it ran or cost " + cost(box) + ": " + box.status());
            return box;
        }
    }

    /**
     * Starts while there is no room for them. HEAVEN_TEST_NO_ROOM is a shell
     * command that takes all room away from new starts, such as by draining
     * every node of a lab, and HEAVEN_TEST_ROOM one that gives it back.
     */
    private static void noRoom() throws Exception {
        String noRoom = System.getenv("HEAVEN_TEST_NO_ROOM"), room = System.getenv("HEAVEN_TEST_ROOM");
        if (noRoom == null || room == null) {
            SKIPPED.add("starts while there is no room: set HEAVEN_TEST_NO_ROOM and HEAVEN_TEST_ROOM");
            System.out.println("     skipped: HEAVEN_TEST_NO_ROOM and HEAVEN_TEST_ROOM are not set");
            return;
        }
        if (SIZE.equals("nested")) throw new IllegalStateException("Run this case with a size that can pause.");
        var api = client().sandboxes();
        List<String> ended = new ArrayList<>(); // runs that ended in the queue
        Sandbox saved = null, held = null, fork = null;
        boolean closed = false;
        try {
            // One with a file on its disk, stopped, and one with a value only in memory, paused.
            saved = api.create(options().labels(Map.of("edge", RUN, "case", "saved")));
            saved.writeFile("/work/kept", "kept".getBytes(StandardCharsets.UTF_8));
            saved = saved.stop();
            held = api.create(options().labels(Map.of("edge", RUN, "case", "held")));
            String value = Long.toHexString(new Random().nextLong() | Long.MIN_VALUE);
            held.exec("read -r v; trap 'printf %s \"$v\" > /work/seen' USR1; echo $$ > /work/pid; while :; do sleep 1 & wait $!; done",
                    new SandboxOptions().stdin(value + "\n").wait(false));
            for (int i = 0; held.exec("test -s /work/pid").exitCode() != 0; i++) {
                check(i < 50, "the program did not start");
                Thread.sleep(100);
            }
            held = held.pause();

            // No start finds room from here on.
            shell(noRoom);
            closed = true;
            SandboxFailedException full;
            try {
                api.create(options().labels(Map.of("edge", RUN, "case", "expired")).queueTimeoutSeconds(5));
                throw new AssertionError("a create started without room");
            } catch (SandboxFailedException e) {
                full = e;
            }
            ended.add(full.sandbox().run());
            // A create that ended in the queue: Heaven ended it, and the SDK deleted nothing.
            var failed = full.sandbox();
            check(failed.state().equals("failed") && "queue_expired".equals(reason(failed)), "the create ended as " + failed.state() + " " + failed.reason());
            check(time(failed, "started_at") == null && cost(failed) == 0, "the create that ended in the queue ran or cost money");
            check(proxy.count(r -> r.method.equals("DELETE")) == 0, "the SDK deleted a sandbox that Heaven ended");

            // The caller's own wait ending first is a timeout, and a new sandbox is deleted.
            String late;
            try {
                api.create(options().labels(Map.of("edge", RUN, "case", "late")).queueTimeoutSeconds(600).timeout(Duration.ofSeconds(3)));
                throw new AssertionError("the create started");
            } catch (SandboxTimeoutException e) {
                check(e.getMessage().contains("so it was deleted"), e.getMessage());
                late = e.sandbox().id();
            }
            var gone = direct.sandboxes().get(late).waitFor();
            check(gone.state().equals("deleted") && time(gone, "started_at") == null, "the create that timed out is " + gone.state());

            // A start, a resume and a fork that end in the queue keep the save.
            Sandbox s = saved, h = held;
            ended.add(expires(() -> s.start(new SandboxOptions().queueTimeoutSeconds(5)), "stopped").run());
            proxy.reset();
            String key = "edge-" + RUN + "-resume";
            proxy.lose = r -> r.path.endsWith("/resume") && proxy.count(x -> x.path.endsWith("/resume")) == 1;
            var resumed = expires(() -> h.resume(new SandboxOptions().queueTimeoutSeconds(5).idempotencyKey(key)), "paused");
            check(proxy.count(r -> r.path.endsWith("/resume")) == 2, "the lost resume was not asked for again");
            ended.add(resumed.run());
            // Sent again with the same key, it is the same resume, and it does not wait again.
            proxy.reset();
            long began = System.nanoTime();
            var repeated = expires(() -> h.resume(new SandboxOptions().queueTimeoutSeconds(600).idempotencyKey(key)), "paused");
            check(repeated.run().equals(resumed.run()) && System.nanoTime() - began < TimeUnit.SECONDS.toNanos(5),
                    "a repeated resume waited again: " + repeated.run() + " after " + resumed.run());
            proxy.reset();
            fork = expires(() -> s.fork(new SandboxOptions().queueTimeoutSeconds(5).stopAfterSeconds(900)
                    .labels(Map.of("edge", RUN, "case", "fork"))), "failed");
            check(proxy.count(r -> r.method.equals("DELETE")) == 0, "the SDK deleted a fork that Heaven ended");
            ended.add(fork.run());

            // A start that the caller stops waiting for stays queued until Heaven gives up on it.
            proxy.reset();
            Sandbox waited;
            try {
                s.start(new SandboxOptions().queueTimeoutSeconds(15).timeout(Duration.ofSeconds(3)));
                throw new AssertionError("the start ran");
            } catch (SandboxTimeoutException e) {
                waited = e.sandbox();
            }
            check(waited.state().equals("queued") && time(waited, "queue_expires_at") != null, "the start is " + waited.state());
            check(proxy.count(r -> r.method.equals("DELETE") || r.path.endsWith("/cancel")) == 0, "a timeout ended a saved sandbox's start");
            var given = direct.sandboxes().getRun(waited.run()).waitFor(Duration.ofSeconds(90));
            check(given.state().equals("stopped") && "queue_expired".equals(reason(given)), "Heaven left it " + given.state() + " " + given.reason());
            ended.add(waited.run());

            // Room again. What ended in the queue stays as it ended.
            shell(room);
            closed = false;
            Thread.sleep(10_000);
            for (String run : ended) {
                var now = direct.sandboxes().getRun(run);
                check(time(now, "started_at") == null && cost(now) == 0, "run " + run + " ran later: " + now.status());
            }
            check(state(saved.id()).equals("stopped") && state(held.id()).equals("paused") && state(fork.id()).equals("failed")
                    && state(failed.id()).equals("failed"), "something that ended in the queue started later");

            // Nothing was lost: the file is on the disk and the program has its value.
            saved = saved.start(new SandboxOptions().stopAfterSeconds(900));
            check(new String(saved.readFile("/work/kept"), StandardCharsets.UTF_8).equals("kept"), "the stopped sandbox lost its file");
            held = held.resume();
            var seen = held.exec("kill -USR1 $(cat /work/pid); for i in $(seq 50); do test -s /work/seen && break; sleep 0.1; done; cat /work/seen");
            check(seen.stdout().equals(value), "the paused program came back with " + seen.stdout() + ", not " + value);
        } finally {
            if (closed) shell(room);
            if (saved != null) saved.delete();
            if (held != null) held.delete();
        }
    }

    /**
     * A site from before queue deadlines and fork labels refuses them with
     * 400 and makes nothing. The same calls without them work as before.
     * The argument older-site runs it, against such a site.
     */
    private static void olderSite() {
        var api = client().sandboxes();
        long before = count(null);
        refused(() -> api.create(options().queueTimeoutSeconds(60)), "queue_timeout_seconds");
        check(proxy.count(r -> r.method.equals("POST")) == 1, "a refused create was sent again");
        check(count(null) == before, "a refused create left a sandbox");
        var box = api.create(options()).stop();
        try {
            long made = count(null);
            refused(() -> box.start(new SandboxOptions().queueTimeoutSeconds(60)), "queue_timeout_seconds");
            refused(() -> box.fork(new SandboxOptions().queueTimeoutSeconds(60)), "queue_timeout_seconds");
            refused(() -> box.fork(new SandboxOptions().labels(Map.of("edge", RUN))), "labels");
            refused(() -> box.fork(new SandboxOptions().labels(Map.of())), "labels");
            refused(() -> box.fork(new SandboxOptions().copyLabels(true)), "copy_labels");
            check(count(null) == made && state(box.id()).equals("stopped"), "a refused change left something");
            // Without them, as before: a fork has no labels.
            var copy = box.fork(new SandboxOptions().stopAfterSeconds(900));
            try {
                check(copy.state().equals("running") && copy.labels().isEmpty(), "a plain fork: " + copy.state() + " " + copy.labels());
            } finally {
                copy.delete();
            }
            var paused = box.start(new SandboxOptions().stopAfterSeconds(900)).pause();
            refused(() -> paused.resume(new SandboxOptions().queueTimeoutSeconds(60)), "queue_timeout_seconds");
            check(state(box.id()).equals("paused") && paused.resume().state().equals("running"), "a refused resume changed the sandbox");
        } finally {
            box.delete();
        }
    }

    /** Run a command of the deployment's, such as HEAVEN_TEST_ROOM. */
    private static void shell(String command) throws Exception {
        var process = new ProcessBuilder("bash", "-c", command).inheritIO().start();
        check(process.waitFor(5, TimeUnit.MINUTES) && process.exitValue() == 0, command + " failed");
    }

    private static void refused(Case call, String field) {
        try {
            call.run();
            throw new AssertionError(field + " was taken: is this site newer?");
        } catch (HeavenException e) {
            check(e.status() != null && e.status() == 400 && field.equals(e.field()), field + ": " + e);
            System.out.println("     " + field + ": " + e.status() + " " + e.code() + ": " + e.getMessage());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    // ---- The docs

    /**
     * Build each Java example of the SDK page against the installed SDK and
     * run it in a folder of its own: a whole program as it is, and a tab with
     * {@code api} and, unless it makes its own, {@code box} as a running
     * sandbox. Each tab has its own setup and check.
     */
    private static void docsExamples(Path scratch) throws Exception {
        String docs = System.getenv("HEAVEN_TEST_DOCS");
        if (docs == null) {
            SKIPPED.add("the Java examples of the docs: HEAVEN_TEST_DOCS names no SDK page");
            System.out.println("     skipped: HEAVEN_TEST_DOCS names no SDK page");
            return;
        }
        var examples = new ArrayList<String[]>(); // title or tab, code
        String info = null;
        var code = new StringBuilder();
        for (String line : Files.readAllLines(Path.of(docs))) {
            if (info == null && line.startsWith("```java ")) {
                info = line.substring(8);
                code.setLength(0);
            } else if (info != null && line.equals("```")) {
                examples.add(new String[] {info, code.toString()});
                info = null;
            } else if (info != null) {
                code.append(line).append('\n');
            }
        }
        check(examples.size() >= 4, "the page has " + examples.size() + " Java examples");
        var box = client().sandboxes().create(options());
        try {
            for (int i = 0; i < examples.size(); i++) {
                String what = examples.get(i)[0], source = examples.get(i)[1];
                Path dir = Files.createDirectories(scratch.resolve("docs-" + i));
                var title = java.util.regex.Pattern.compile("title=\"(\\w+)\\.java\"").matcher(what);
                String main;
                if (title.find()) {
                    main = title.group(1);
                    Files.writeString(dir.resolve(main + ".java"), source);
                    check(runExample(dir, main).equals("Linux\n"), main + " printed something else");
                    System.out.println("     ran " + main + ".java");
                    continue;
                }
                check(what.equals("tab=\"Java\""), "an example that this check cannot run: " + what);
                main = "Example" + i;
                String shared = "docs-" + RUN; // this run's own name for the sandbox that programs share
                source = source.replace("getOrCreate(\"web\"", "getOrCreate(\"" + shared + "\"");
                Files.writeString(dir.resolve(main + ".java"), """
                        import dev.heaven.sdk.*;
                        import java.io.IOException;
                        import java.io.UncheckedIOException;
                        import java.nio.file.Files;
                        import java.nio.file.Path;
                        import java.security.MessageDigest;
                        import java.util.HexFormat;
                        import java.util.Map;

                        public final class %s {
                            public static void main(String[] args) throws Exception {
                                var api = Heaven.builder().baseUrl(System.getenv("HEAVEN_TEST_ORIGIN")).build().sandboxes();
                        %s%s    }
                        }
                        """.formatted(main, source.contains("var box = ") ? "" : "        var box = api.get(args[0]);\n", source.indent(8)));
                if (source.contains(".update(")) {
                    String out = runExample(dir, main, box.id());
                    var now = direct.sandboxes().get(box.id());
                    check(out.isEmpty() && Long.valueOf(3600).equals(((Number) now.status().get("idle_timeout_seconds")).longValue()),
                            "after the update example it pauses after " + now.status().get("idle_timeout_seconds"));
                } else if (source.contains("npm test")) {
                    box.exec("mkdir -p /work/app");
                    box.writeFile("/work/app/package.json", """
                            {"scripts": {"test": "node -e \\"console.log(process.env.CI === '1' ? 'tests passed' : 'CI is not set')\\""}}
                            """.getBytes(StandardCharsets.UTF_8));
                    String out = runExample(dir, main, box.id());
                    check(out.contains("tests passed\n") && out.endsWith("\n0\n"), "the command example printed " + out);
                } else if (source.contains(".upload(") && source.contains(".download(")) {
                    Path project = Files.createDirectories(dir.resolve("project/test-results"));
                    Files.writeString(project.resolve("report.xml"), "<testsuite tests=\"1\"/>\n");
                    Files.writeString(dir.resolve("project/package.json"), "{}\n");
                    String out = runExample(dir, main, box.id());
                    check(out.isEmpty() && Files.readString(dir.resolve("test-results/report.xml")).equals("<testsuite tests=\"1\"/>\n"),
                            "the copy example brought back something else");
                    check(box.exec("cat /work/project/package.json").stdout().equals("{}\n"), "the copy example did not upload the project");
                } else if (source.contains(shared)) {
                    Files.writeString(Files.createDirectories(dir.resolve("app")).resolve("a.txt"), "one\n");
                    try {
                        runExample(dir, main);
                        var made = direct.sandboxes().get(shared);
                        check(made.exec("cat /work/app/a.txt && echo two >/work/app/a.txt").stdout().equals("one\n"), "the shared example did not upload");
                        made.stop();
                        runExample(dir, main);
                        var again = direct.sandboxes().get(shared);
                        check(again.id().equals(made.id()) && again.exec("cat /work/app/a.txt").stdout().equals("two\n"),
                                "the shared example did not go on with its sandbox");
                    } finally {
                        // It has no label of this run, so cleanUp does not find it.
                        for (var left : direct.sandboxes().list()) if (shared.equals(left.name())) left.delete();
                    }
                } else if (source.contains("job.json")) {
                    var started = box.exec("echo one; echo two; exit 3", new SandboxOptions().wait(false));
                    Files.writeString(dir.resolve("job.json"), "{\"sandbox\": \"" + box.id() + "\", \"job\": \"" + started.id() + "\"}");
                    String first = runExample(dir, main, box.id()), second = runExample(dir, main, box.id());
                    check(first.equals("one\ntwo\nfinished 3\n") && second.equals("finished 3\n"), "the reference example printed " + first + "and then " + second);
                } else if (source.contains("events.gz")) {
                    byte[] events = new byte[3_000_000];
                    new Random(1).nextBytes(events);
                    Files.write(dir.resolve("events.log"), events);
                    runExample(dir, main, box.id());
                    String sum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(events));
                    check(box.exec("gunzip -c events.gz | sha256sum").stdout().startsWith(sum + " "), "the input example sent something else");
                } else if (source.contains(".edit(")) {
                    box.exec("mkdir -p /work/app");
                    box.writeFile("/work/app/config.json", "{\"debug\": true}\n".getBytes(StandardCharsets.UTF_8));
                    runExample(dir, main, box.id());
                    check(box.exec("cat /work/app/config.json").stdout().equals("{\"debug\": false}\n"), "the edit example wrote something else");
                } else {
                    throw new AssertionError("a Java example that this check cannot run:\n" + source);
                }
                System.out.println("     ran the example " + (i + 1) + " of " + examples.size());
            }
        } finally {
            box.delete();
        }
    }

    /** Compile {@code main}.java in {@code dir} against this classpath, run it there and return what it printed. */
    private static String runExample(Path dir, String main, String... args) throws Exception {
        String cp = System.getProperty("java.class.path");
        var javac = javax.tools.ToolProvider.getSystemJavaCompiler();
        int status = javac.run(null, null, null, "-Xlint:all", "-Werror", "-d", dir.toString(), "-cp", cp, dir.resolve(main + ".java").toString());
        check(status == 0, main + " does not compile");
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", dir + java.io.File.pathSeparator + cp));
        for (String trust : List.of("javax.net.ssl.trustStore", "javax.net.ssl.trustStorePassword")) {
            if (System.getProperty(trust) != null) command.add("-D" + trust + "=" + System.getProperty(trust));
        }
        command.add(main);
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        process.getOutputStream().close();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        check(process.waitFor(5, TimeUnit.MINUTES) && process.exitValue() == 0, main + " failed:\n" + out);
        return out;
    }

    private static void cleanUp() {
        for (var box : direct.sandboxes().list(null, Map.of("edge", RUN))) {
            try {
                box.delete();
                System.out.println("     deleted a sandbox left by a failed case: " + box.id());
            } catch (HeavenException e) {
                System.out.println("     could not delete " + box.id() + ": " + e);
            }
        }
    }

    // ---- The proxy

    /** One request as the proxy saw it. */
    static final class Seen {
        final String method;
        final String path;
        final byte[] body;
        /** The answer from the deployment, once it came. */
        volatile String answer;

        Seen(String method, String path, byte[] body) {
            this.method = method;
            this.path = path;
            this.body = body;
        }

        boolean is(String method, String path) {
            return this.method.equals(method) && this.path.equals(path);
        }

        /** The step of a transfer, or null. */
        String step() {
            return field("step");
        }

        /** Whether a transfer's step in this direction (pack or unpack) was answered as done. */
        boolean done(String step, String direction) {
            return step.equals(step()) && direction.equals(field("direction")) && answer != null && !answer.contains("\"growing\":true")
                    && !answer.contains("\"error\"");
        }

        private String field(String name) {
            if (!path.endsWith("/transfer")) return null;
            var m = java.util.regex.Pattern.compile("\"" + name + "\":\"([a-z]+)\"").matcher(new String(body, StandardCharsets.UTF_8));
            return m.find() ? m.group(1) : null;
        }
    }

    /** Forwards to the deployment. It can lose an answer after the work is done, or stand in for Heaven while it is away. */
    static final class Proxy implements AutoCloseable {
        private static final int[] PAGES = {503, 500, 520, 502, 522, 524, 530};
        private static final Set<String> HOP = Set.of("connection", "content-length", "host", "transfer-encoding", "expect", "upgrade", "keep-alive");
        private final URI origin;
        private final HttpServer server;
        private final HttpClient upstream = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).build();
        final List<Seen> seen = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger refused = new AtomicInteger();
        private volatile long awayUntil;
        volatile Predicate<Seen> covers = r -> true;
        volatile Predicate<Seen> lose = r -> false;
        volatile java.util.function.Consumer<Seen> after = r -> {};
        volatile java.util.function.Function<Seen, CountDownLatch> hold = r -> null;
        private final AtomicReference<String> created = new AtomicReference<>();

        Proxy(URI origin) throws IOException {
            this.origin = origin;
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/", this::serve);
            server.setExecutor(Executors.newCachedThreadPool(r -> {
                var t = new Thread(r, "edge-proxy");
                t.setDaemon(true);
                return t;
            }));
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void reset() {
            seen.clear();
            refused.set(0);
            awayUntil = 0;
            covers = r -> true;
            lose = r -> false;
            after = r -> {};
            hold = r -> null;
        }

        void away(Duration d) {
            awayUntil = System.nanoTime() + d.toNanos();
        }

        long count(Predicate<Seen> which) {
            synchronized (seen) {
                return seen.stream().filter(which).count();
            }
        }

        /** The sandbox that the last create answered. */
        String created() {
            return created.get();
        }

        private void serve(HttpExchange ex) throws IOException {
            byte[] body;
            try (InputStream in = ex.getRequestBody()) {
                body = in.readAllBytes();
            }
            String path = ex.getRequestURI().getRawPath();
            var r = new Seen(ex.getRequestMethod(), path, body);
            seen.add(r);
            if (System.nanoTime() < awayUntil && covers.test(r)) {
                // The pages of a proxy in front of Heaven, Cloudflare's among them.
                int status = PAGES[refused.getAndIncrement() % PAGES.length];
                byte[] page = status == 522 ? new byte[0] : ("<html>" + status + "</html>").getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "text/html");
                ex.sendResponseHeaders(status, page.length == 0 ? -1 : page.length);
                if (page.length > 0) ex.getResponseBody().write(page);
                ex.close();
                return;
            }
            var wait = hold.apply(r);
            if (wait != null) {
                try {
                    wait.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            String query = ex.getRequestURI().getRawQuery();
            var req = HttpRequest.newBuilder(origin.resolve(path + (query == null ? "" : "?" + query)))
                    .method(r.method, body.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
            ex.getRequestHeaders().forEach((name, values) -> {
                if (!HOP.contains(name.toLowerCase(Locale.ROOT))) values.forEach(v -> req.header(name, v));
            });
            HttpResponse<byte[]> resp;
            try {
                resp = upstream.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            r.answer = text(resp);
            if (r.is("POST", "/v2/sandboxes")) {
                var m = java.util.regex.Pattern.compile("\"sandbox\":\"([A-Za-z0-9_-]+)\"").matcher(r.answer);
                if (m.find()) created.set(m.group(1));
            }
            after.accept(r);
            if (lose.test(r)) throw new IOException("the answer is lost on purpose");
            resp.headers().map().forEach((name, values) -> {
                if (!HOP.contains(name.toLowerCase(Locale.ROOT)) && !name.startsWith(":")) ex.getResponseHeaders().put(name, values);
            });
            byte[] out = resp.body();
            ex.sendResponseHeaders(resp.statusCode(), out.length == 0 ? -1 : out.length);
            if (out.length > 0) ex.getResponseBody().write(out);
            ex.close();
        }

        private static String text(HttpResponse<byte[]> resp) throws IOException {
            byte[] body = resp.body();
            if (resp.headers().firstValue("Content-Encoding").orElse("").equalsIgnoreCase("gzip")) {
                try (var in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(body))) {
                    body = in.readAllBytes();
                }
            }
            return new String(body, StandardCharsets.UTF_8);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
