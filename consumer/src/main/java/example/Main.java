package example;

import dev.heaven.sdk.Computer;
import dev.heaven.sdk.ComputerFilter;
import dev.heaven.sdk.CreateRequest;
import dev.heaven.sdk.Created;
import dev.heaven.sdk.DeleteResult;
import dev.heaven.sdk.ExecResult;
import dev.heaven.sdk.Heaven;
import dev.heaven.sdk.HeavenException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Uses the installed SDK only through its public API, against the stand-in
 * lobby at the address it is given, and exits 1 at the first surprise.
 */
public final class Main {
    public static void main(String[] args) {
        Heaven heaven = Heaven.builder().apiKey("heaven1-dummy-key").baseUrl(args[0]).build();

        List<String> before = names(heaven);
        check(before.contains("my-api"), "the Computer from before is listed: " + before);

        String requestId = Heaven.newRequestId();
        Created created = heaven.computers().createAndWait(
                CreateRequest.builder().name("consumer-box").pool("web").requestId(requestId).build(), Duration.ofMinutes(1));
        check(created.ok(), "created: " + created.operation());
        check(requestId.equals(created.accepted().requestId()), "the create answers the caller's request ID");

        // The same create again, by its request ID, is the first answer, not a second Computer.
        Created again = heaven.computers().createAndWait(
                CreateRequest.builder().name("consumer-box").pool("web").requestId(requestId).build(), Duration.ofMinutes(1));
        check(again.computerId().equals(created.computerId()), "a repeat answers the first create");

        ExecResult uname = heaven.exec("consumer-box", "uname -a");
        check(uname.ok() && uname.text().startsWith("Linux "), "uname: " + uname.text());
        ExecResult silent = heaven.exec("consumer-box", "exit 3");
        check(silent.exitCode() == 3 && silent.output().length == 0, "a silent exit 3: " + silent);

        try {
            heaven.computers().get("no-such-box");
            check(false, "a missing Computer is not_found");
        } catch (HeavenException e) {
            check(e.is(HeavenException.NOT_FOUND) && e.status() == 404 && e.fromHeaven(), "not_found: " + e);
        }

        Map<String, Object> listed = heaven.command("ls", Map.of("pool", "web")).dataMap();
        check(listed.containsKey("computers"), "command() reads through the catalog: " + listed.keySet());

        // Clean up only what this run made, by its ID.
        DeleteResult deleted = heaven.computers().delete(List.of(created.computerId()), null);
        check(deleted.failed().isEmpty() && deleted.results().size() == 1, "deleted: " + deleted);
        check(names(heaven).equals(before), "only the new Computer is gone: " + names(heaven));

        System.out.println("consumer: ok (" + created.name() + " created, run, deleted; " + before + " left)");
    }

    static List<String> names(Heaven heaven) {
        List<String> out = new ArrayList<>();
        for (Computer c : heaven.computers().all(ComputerFilter.ALL)) out.add(c.name());
        return out;
    }

    static void check(boolean ok, String what) {
        if (!ok) {
            System.err.println("consumer: FAILED: " + what);
            System.exit(1);
        }
    }
}
