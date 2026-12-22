import dev.heaven.sdk.Heaven;

/** Run hvn auth login once or set HEAVEN_API_KEY. */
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
