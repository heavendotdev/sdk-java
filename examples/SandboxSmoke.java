import dev.heaven.sdk.Heaven;
import java.time.Duration;
import java.util.Arrays;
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
        check(project.get("project") instanceof java.util.Map<?, ?> info
                && project.get("selected").equals(info.get("id")), "wrong project selected");
        var op = "smoke-" + Heaven.newRequestId();
        var timeout = Duration.ofMinutes(1);
        var size = System.getenv("HEAVEN_TEST_MEMORY_SIZE");
        try (var accepted = api.createDetached(null, size, 60, op)) {
            var retry = api.createDetached(null, size, 60, op);
            check(retry.id().equals(accepted.id()) && retry.ticket().equals(accepted.ticket()), "create retry changed the target");
            var box = api.ticket(accepted.ticket()).waitFor(timeout);
            check(box.phase().equals("running") && box.id().equals(accepted.id()), "ticket did not reach running");
            check(api.connect(box.id()).id().equals(box.id()), "reconnect changed sandbox");
            check(api.list().stream().anyMatch(s -> s.id().equals(box.id())), "missing sandbox");
            var file = "/var/tmp/heaven-sdk-smoke";
            var bytes = new byte[]{0, -1, 65};
            check(box.writeFile(file, bytes) == bytes.length, "short upload");
            check(Arrays.equals(box.readFile(file), bytes), "file differed after download");
            var job = box.execDetached("printf smoke", null);
            var result = box.result(job.job()).waitFor(timeout);
            check(result.exitCode() == 0 && result.text().equals("smoke"), "command failed");
            var logs = box.logs(job.job(), 0);
            check(Arrays.equals(logs.output(), result.output()) && logs.next() == 5, "logs differed from result");
            check(api.wallet().containsKey("available"), "missing balance");
            check("files".equals(box.stop(timeout).persistence()), "stop did not keep files");
            check(box.start(size, 60, timeout).phase().equals("running"), "start did not reach running");
            check(Arrays.equals(box.readFile(file), bytes), "file differed after stop and start");
            if (size != null) {
                check("memory".equals(box.suspend(timeout).persistence()), "suspend did not keep memory");
                check(box.resume(size, 60, timeout).phase().equals("running"), "resume did not reach running");
            }
        }
    }
}
