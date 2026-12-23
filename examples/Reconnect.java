import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.SYNC;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

import dev.heaven.sdk.Heaven;
import dev.heaven.sdk.HeavenException;
import dev.heaven.sdk.SandboxJobReference;
import dev.heaven.sdk.SandboxOptions;
import dev.heaven.sdk.Sandboxes;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

/**
 * Follow a command through a restart of this program. Stop it at any time and
 * run it again: it goes on after the last output it showed. Each run has one
 * sandbox of its own, which stops by itself after ten minutes, and one command.
 */
public final class Reconnect {
    private static final long LIMIT = 600;

    public static void main(String[] args) throws IOException {
        var file = Path.of("reconnect-java.properties");
        try {
            follow(Heaven.fromEnvironment().sandboxes(), file);
        } catch (HeavenException e) {
            System.err.println(e.getMessage() + "\nRun this program again to go on. To give up, delete the sandbox in " + file + ", then the file.");
            System.exit(1);
        }
    }

    static void follow(Sandboxes api, Path file) throws IOException {
        var run = new Properties();
        if (Files.exists(file)) {
            try (var in = Files.newBufferedReader(file)) {
                run.load(in);
            }
        } else {
            // Saved before anything is sent. A request that is sent again with it finds
            // the sandbox and the command of this run, and makes nothing twice.
            save(run, file, "key", Heaven.newIdempotencyKey());
        }
        var key = run.getProperty("key");
        if (key == null) throw new IOException(file + " is not a run of this program.");

        if (run.getProperty("sandbox") == null) {
            var made = api.create(once(key + "-sandbox").stopAfterSeconds(LIMIT));
            save(run, file, "sandbox", made.id());
        }
        var box = api.get(run.getProperty("sandbox"));
        if (run.getProperty("finished") == null) {
            box = box.waitFor();
            // The command goes on where it was. A resume needs a limit of its own.
            if (box.state().equals("paused")) box = box.resume(new SandboxOptions().stopAfterSeconds(LIMIT));
            if (run.getProperty("job") == null) {
                var started = box.exec("for i in $(seq 60); do echo $i; sleep 1; done", once(key + "-command"));
                save(run, file, "job", started.reference().toJson());
            }
            var reference = SandboxJobReference.fromJson(run.getProperty("job"));
            var job = api.attach(reference);
            job.stream(reference.after(), chunk -> {
                if (chunk.truncated()) System.err.println("Some output is missing here.");
                // Raw, because a stop of this program can cut a character in two.
                System.out.writeBytes(chunk.stdoutRaw());
                System.err.writeBytes(chunk.stderrRaw());
                save(run, file, "job", chunk.reference(chunk.next()).toJson());
            });
            var ended = job.waitFor();
            System.out.println(ended.state() + ", exit code " + ended.exitCode());
            if (!ended.state().equals("finished")) {
                System.out.println("Sandbox " + box.id() + " and " + file + " are kept, so you can look into it.");
                return;
            }
            save(run, file, "finished", "true");
        }
        // This run made the sandbox, so nobody else uses it. Use stop() to keep its files.
        box.delete(new SandboxOptions().idempotencyKey(key + "-delete"));
        Files.delete(file);
    }

    private static SandboxOptions once(String key) {
        return new SandboxOptions().idempotencyKey(key).wait(false);
    }

    /** Replace the file in one step, so a crash leaves the old one or the new one. */
    private static void save(Properties run, Path file, String name, String value) {
        run.setProperty(name, value);
        var next = Path.of(file + ".new");
        try {
            try (var out = Files.newBufferedWriter(next, CREATE, TRUNCATE_EXISTING, WRITE, SYNC)) {
                run.store(out, null);
            }
            Files.move(next, file, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
