package dev.heaven.sdk;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** The sandboxes of the project that the key belongs to. Use {@link Heaven#sandboxes()}. */
public final class Sandboxes {
    static final Duration DEFAULT_WAIT = Duration.ofMinutes(5);
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    /** The longest that Heaven holds an answer until there is news, in seconds. */
    private static final int MAX_HOLD = 20;
    private static final long POLL = Duration.ofMillis(250).toNanos();

    final Heaven client;

    Sandboxes(Heaven client) {
        this.client = client;
    }

    /** One wait of the caller's, over as many reads as it takes. */
    final class Wait {
        private final Long end;
        private Long last;
        /** What to throw when the time is up. */
        Supplier<HeavenException> late;

        /** A wait for up to {@code timeout}, or without a limit when that is null. */
        Wait(Duration timeout, Supplier<HeavenException> late) {
            this.end = timeout == null ? null : client.clock.nanos() + timeout.toNanos();
            this.late = late;
        }

        /** The time left, or null without a limit. Throws when there is none. */
        Duration left() {
            if (end == null) return null;
            long left = end - client.clock.nanos();
            if (left <= 0) throw late.get();
            return Duration.ofNanos(left);
        }

        Duration atMost(Duration d) {
            Duration left = left();
            return left == null || left.compareTo(d) > 0 ? d : left;
        }

        /** Whole seconds for Heaven to hold an answer that must arrive a second before the wait ends. */
        int hold() {
            if (end == null) return MAX_HOLD;
            long left = Duration.ofNanos(end - client.clock.nanos()).minusSeconds(1).toSeconds();
            return (int) Math.max(0, Math.min(MAX_HOLD, left));
        }

        /** The hold for a request that begins now. */
        int begin() {
            last = client.clock.nanos();
            return hold();
        }

        /**
         * Read again. A read that Heaven holds goes at once, but no sooner
         * than a poll after the read before it.
         */
        Map<String, Object> read(String path) {
            left();
            long pause = POLL;
            if (hold() > 0) pause = last == null ? 0 : POLL - (client.clock.nanos() - last);
            if (pause > 0) client.pause(atMost(Duration.ofNanos(pause)), null);
            left();
            var call = new Heaven.Call("GET", path);
            call.hold = begin();
            call.wait = this;
            if (call.hold > 0) call.query = Map.of("wait_seconds", call.hold);
            return Fields.map(client.send(call));
        }
    }

    /** One part of a path. A value that could change the address is refused before anything is sent. */
    static String segment(String value) {
        if (value == null || !SEGMENT.matcher(value).matches()) {
            throw new IllegalArgumentException("'" + value + "' is not 1 to 64 letters, digits, dashes or underscores. Nothing was sent.");
        }
        return value;
    }

    static String sandboxPath(String sandbox) {
        return "/v2/sandboxes/" + segment(sandbox);
    }

    static String runPath(String run) {
        return "/v2/runs/" + segment(run);
    }

    Map<String, Object> read(String path) {
        return client.request("GET", path, null, null);
    }

    Map<String, Object> post(String path, Map<String, Object> fields, String key) {
        return client.request("POST", path, fields, key);
    }

    /**
     * Make a new sandbox and wait for it to run. If it does not, delete it.
     * Otherwise it could go on or start later, and cost money unnoticed.
     */
    Sandbox begin(String path, Map<String, Object> fields, SandboxOptions options) {
        var call = new Heaven.Call("POST", path);
        if (options.idempotencyKey != null) call.key(options.idempotencyKey);
        call.body = fields;
        call.needsReceipt = options.wait;
        var box = new Sandbox(this, Fields.map(client.send(call)), "running");
        if (!options.wait) return box;
        // A request that repeats an earlier key can answer a sandbox with work in it.
        boolean unused = options.idempotencyKey == null || box.waiting();
        try {
            return box.waitFor(options.timeoutOr(DEFAULT_WAIT));
        } catch (SandboxFailedException e) {
            if (unused && !List.of("deleted", "failed").contains(e.state())) abandon(box, e);
            throw e;
        } catch (SandboxTimeoutException e) {
            abandon(box, e);
            throw new SandboxTimeoutException(e.sandbox(), null, "The sandbox did not start in time, so it was deleted. "
                    + "Set a longer timeout, or use wait(false) to keep it in the queue.");
        } catch (RuntimeException e) {
            abandon(box, e);
            throw e;
        }
    }

    private static void abandon(Sandbox box, RuntimeException why) {
        try {
            box.discard(false);
        } catch (HeavenException e) {
            var error = new HeavenException("cleanup_failed", "Sandbox " + box.id() + " did not start, and deleting it failed. "
                    + "It can still start and cost money, so delete it by that ID.", null, Map.of(), null);
            error.about(box.run(), null);
            error.initCause(e);
            error.addSuppressed(why);
            throw error;
        }
    }

    /** Create a sandbox with the project's defaults and wait until it runs. */
    public Sandbox create() {
        return create(new SandboxOptions());
    }

    /**
     * Create a sandbox and wait until it runs. If it does not start within the
     * timeout of 5 minutes, it is deleted and this throws. Use it in a
     * try-with-resources block to delete it at the end, whatever happens.
     */
    public Sandbox create(SandboxOptions options) {
        return begin("/v2/sandboxes", options.all(), options);
    }

    /** Read a sandbox by its ID or name. */
    public Sandbox get(String sandbox) {
        return new Sandbox(this, read(sandboxPath(sandbox)), null);
    }

    /** Read one run of a sandbox, such as one that you started before your program restarted. */
    public Sandbox getRun(String run) {
        return new Sandbox(this, read(runPath(run)), null);
    }

    /** Read the project's sandboxes, newest first, without the deleted ones. */
    public List<Sandbox> list() {
        return list(null, null);
    }

    /**
     * Read the project's sandboxes, newest first. Choose one or more states,
     * or labels that all have to match. Either can be null. Deleted sandboxes
     * are only listed when you ask for that state.
     */
    public List<Sandbox> list(Collection<String> states, Map<String, String> labels) {
        Map<String, Object> query = new LinkedHashMap<>();
        if (states != null) query.put("state", String.join(",", states));
        if (labels != null) {
            query.put("label", labels.entrySet().stream().map(l -> l.getKey() + ":" + l.getValue()).collect(Collectors.joining(",")));
        }
        query.put("limit", 200);
        List<Sandbox> boxes = new ArrayList<>();
        while (true) {
            var page = client.request("GET", "/v2/sandboxes", query, null);
            for (Object box : Fields.list(page, "sandboxes")) boxes.add(new Sandbox(this, Fields.map(box), null));
            String next = Fields.str(page, "next_cursor");
            if (next == null) return boxes;
            query.put("cursor", next);
        }
    }

    /** Read the project and what this key may do in it ({@code actions}). */
    public Map<String, Object> project() {
        return read("/v2/project");
    }

    /**
     * Read the project's credit, in millionths of a US dollar.
     * {@code cap_micros} is null without a spending cap.
     */
    public Map<String, Object> wallet() {
        return read("/v2/project/wallet");
    }

    /** List the project's snapshots. */
    public List<Map<String, Object>> snapshots() {
        return Fields.list(read("/v2/snapshots"), "snapshots").stream().map(Fields::map).toList();
    }

    /**
     * Delete a snapshot. Sandboxes that started from it keep their disks. Its
     * name cannot be used again.
     */
    public Map<String, Object> deleteSnapshot(String name) {
        return client.request("DELETE", "/v2/snapshots/" + segment(name), null, null);
    }
}
