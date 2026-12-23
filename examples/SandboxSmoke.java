import dev.heaven.sdk.Heaven;
import dev.heaven.sdk.SandboxCopy;
import dev.heaven.sdk.SandboxOptions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Run only against an ephemeral project with test credit. */
public class SandboxSmoke {
    private static void check(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    public static void main(String[] args) throws IOException {
        var origin = Objects.requireNonNull(System.getenv("HEAVEN_TEST_ORIGIN"));
        var api = Heaven.builder().baseUrl(origin).build().sandboxes();
        var project = api.project();
        check(project.get("project") instanceof Map<?, ?> info
                && project.get("selected").equals(info.get("id")), "wrong project selected");
        var memory = System.getenv("HEAVEN_TEST_MEMORY_SIZE");
        var options = new SandboxOptions().size(memory).stopAfterSeconds(60).labels(Map.of("test", "smoke"))
                .idempotencyKey("smoke-" + Heaven.newIdempotencyKey());
        var limit = new SandboxOptions().stopAfterSeconds(60);
        var accepted = api.create(options);
        try {
            var repeated = api.create(options.wait(false));
            check(repeated.id().equals(accepted.id()) && repeated.run().equals(accepted.run()), "create retry changed the target");
            repeated.waitFor();
            var box = api.getRun(accepted.run());
            check(box.state().equals("running") && box.id().equals(accepted.id()), "the run did not reach running");
            check(api.get(box.name()).id().equals(box.id()), "the name led to another sandbox");
            check(api.list(List.of("running"), Map.of("test", "smoke")).stream().anyMatch(s -> s.id().equals(box.id())), "missing sandbox");

            var file = "/var/tmp/heaven-sdk-smoke";
            var bytes = new byte[] {0, -1, 65};
            check(box.writeFile(file, bytes) == bytes.length, "short upload");
            check(Arrays.equals(box.readFile(file), bytes), "file differed after download");
            var job = box.exec("printf smoke", new SandboxOptions().wait(false));
            var result = box.result(job.id()).waitFor();
            check(result.exitCode() == 0 && result.stdout().equals("smoke"), "command failed");
            check(box.logs(job.id(), result.next()).stdout().isEmpty(), "logs repeated what was read");
            check(api.wallet().containsKey("available_micros"), "missing balance");

            // Every size keeps its files. A second stop changes nothing.
            for (int i = 0; i < 2; i++) check(box.stop().state().equals("stopped"), "stop did not keep files");
            check(box.start(limit).state().equals("running"), "start did not run");
            check(Arrays.equals(box.readFile(file), bytes), "file lost across stop");
            if (memory != null) {
                var timed = box.update(new SandboxOptions().idleTimeoutSeconds(600).stopAfterSeconds(3600)).status();
                check(((Number) timed.get("idle_timeout_seconds")).intValue() == 600 && timed.get("stop_at") != null, "update did not set the times");
                timed = box.update(new SandboxOptions().stopAfterSeconds(0)).status();
                check(((Number) timed.get("idle_timeout_seconds")).intValue() == 600 && timed.get("stop_at") == null, "update changed the wrong time");
                // A folder goes in, a command reads it and answers live, and the folder comes out.
                Path local = Files.createTempDirectory("heaven-smoke");
                try {
                    Files.writeString(local.resolve("in.txt"), "in\n");
                    check(box.upload(local, "smoke").equals(new SandboxCopy(1, List.of(), List.of())), "the folder did not arrive");
                    var live = new StringBuilder();
                    var made = box.exec("cat in.txt - > out.txt; printf %s \"$WHO\"; echo problem >&2; exit 3", new SandboxOptions()
                            .cwd("/work/smoke").env(Map.of("WHO", "smoke")).stdin(new byte[] {-1, '\n'}).onStdout(live::append));
                    check(made.exitCode() == 3 && made.stdout().equals("smoke") && made.stderr().equals("problem\n")
                            && live.toString().equals("smoke"), "the command got something else than it was given");
                    check(box.download("smoke", local.resolve("back")).files() == 2, "the folder did not come back");
                    check(Arrays.equals(Files.readAllBytes(local.resolve("back/out.txt")), new byte[] {'i', 'n', '\n', -1, '\n'}),
                            "a file came back changed");
                } finally {
                    try (var all = Files.walk(local)) {
                        for (Path p : all.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
                    }
                }
                var cancelled = box.exec("sleep 600", new SandboxOptions().wait(false)).cancel(new SandboxOptions().force(true));
                check(cancelled.state().equals("cancelled"), "cancel left the command");
                check(box.pause().state().equals("paused"), "pause did not keep memory");
                check(box.resume(limit).state().equals("running"), "resume did not run");
            }
        } finally {
            check(accepted.delete().state().equals("deleted"), "delete left the sandbox");
        }
    }
}
