import dev.heaven.sdk.Heaven;
import dev.heaven.sdk.SandboxOptions;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Run only against an ephemeral project with test credit. */
public class SandboxSmoke {
    private static void check(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    public static void main(String[] args) {
        var origin = Objects.requireNonNull(System.getenv("HEAVEN_TEST_ORIGIN"));
        var api = Heaven.builder().baseUrl(origin).build().sandboxes();
        var project = api.project();
        check(project.get("project") instanceof Map<?, ?> info
                && project.get("selected").equals(info.get("id")), "wrong project selected");
        var memory = System.getenv("HEAVEN_TEST_MEMORY_SIZE");
        var options = new SandboxOptions().size(memory).stopAfterSeconds(60).labels(Map.of("test", "smoke"))
                .wait(false).idempotencyKey("smoke-" + Heaven.newIdempotencyKey());
        var limit = new SandboxOptions().stopAfterSeconds(60);
        var accepted = api.create(options);
        try {
            var repeated = api.create(options);
            check(repeated.id().equals(accepted.id()) && repeated.run().equals(accepted.run()), "create retry changed the target");
            accepted.waitFor();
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
                check(box.pause().state().equals("paused"), "pause did not keep memory");
                check(box.resume(limit).state().equals("running"), "resume did not run");
            }
        } finally {
            check(accepted.delete().state().equals("deleted"), "delete left the sandbox");
        }
    }
}
