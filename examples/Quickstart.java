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
