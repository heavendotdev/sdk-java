import dev.heaven.sdk.Heaven;
import dev.heaven.sdk.SandboxOptions;

/** Run hvn auth login once or set HEAVEN_API_KEY. */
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
