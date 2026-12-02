import dev.heaven.sdk.Accepted;
import dev.heaven.sdk.CreateRequest;
import dev.heaven.sdk.DeleteResult;
import dev.heaven.sdk.ExecResult;
import dev.heaven.sdk.Heaven;
import dev.heaven.sdk.HeavenException;
import dev.heaven.sdk.Operation;
import java.io.PrintStream;
import java.time.Duration;
import java.util.List;

/**
 * Creates a Computer, waits for it, runs a command in it and deletes it.
 *
 * <pre>
 * export HEAVEN_API_KEY=heaven1...
 * java -cp "$(cat target/classpath.txt):target/heaven-sdk-0.1.1.jar" examples/Quickstart.java my-first-box --pool web
 * </pre>
 *
 * (README.md says how to make target/classpath.txt.)
 *
 * Its key needs {@code create}, {@code operation view}, {@code exec} and
 * {@code delete}. Without {@code --pool} it uses your default pool;
 * {@code --keep} leaves the Computer. It deletes only the Computer this run
 * created, by its ID: a name already taken is refused and nothing is deleted.
 */
public final class Quickstart {
    public static void main(String[] args) {
        String name = null, pool = null, baseUrl = null;
        boolean keep = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--pool" -> pool = args[++i];
                case "--keep" -> keep = true;
                case "--base-url" -> baseUrl = args[++i]; // a stand-in lobby, for tests
                default -> name = args[i];
            }
        }
        if (name == null) {
            System.err.println("usage: Quickstart NAME [--pool POOL] [--keep]");
            System.exit(2);
        }
        Heaven.Builder b = Heaven.builder();
        if (baseUrl != null) b.baseUrl(baseUrl);
        try {
            System.exit(run(b.build(), name, pool, keep, System.out));
        } catch (HeavenException e) {
            String hint = e.action() != null ? " (run: " + e.action().line() + ")" : "";
            System.err.println(e.kind() + ": " + e.getMessage() + hint);
            System.exit(1);
        }
    }

    public static int run(Heaven heaven, String name, String pool, boolean keep, PrintStream out) {
        // One request ID for every attempt at this create: the SDK sends it
        // again after a lost answer, and Heaven answers the first attempt
        // instead of making a second Computer.
        CreateRequest request = CreateRequest.builder().name(name).pool(pool).requestId(Heaven.newRequestId()).build();
        Accepted created = heaven.computers().create(request);
        // From here the Computer is this run's. Clean up by its ID, never by
        // a name that could by then be someone else's.
        String id = created.operation().computerId();
        out.println("Creating " + created.name() + " (" + created.sshDest() + "), request " + created.requestId());
        try {
            Operation op = heaven.operations().waitFor(created.operation(), Duration.ofMinutes(5));
            if (!op.ok()) {
                out.println("Create ended " + op.state() + (op.message() != null ? ": " + op.message() : ""));
                return 1;
            }
            ExecResult result = heaven.exec(created.name(), "uname -a");
            out.println("exit " + result.exitCode() + ": " + result.text().strip());
            return result.ok() ? 0 : 1;
        } finally {
            if (!keep) {
                DeleteResult deleted = heaven.computers().delete(List.of(id), null);
                for (DeleteResult.Deleted r : deleted.results()) {
                    out.println("Deleting " + r.computerName() + ": "
                            + (r.error() != null ? r.error().message() : r.operation().state()));
                }
            }
        }
    }
}
