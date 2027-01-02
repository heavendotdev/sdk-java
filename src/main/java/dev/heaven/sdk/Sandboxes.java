package dev.heaven.sdk;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** The sandboxes of the project that the key belongs to. Use {@link Heaven#sandboxes()}. */
public final class Sandboxes {
    static final Duration DEFAULT_WAIT = Duration.ofMinutes(5);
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
        /** The first answer that this wait saw. */
        private Sandbox first;
        /** Whether all that this wait saw was that one start, not running yet, so nobody can have work in the sandbox. */
        private boolean unused = true;

        /** A wait for up to {@code timeout}, or without a limit when that is null. */
        Wait(Duration timeout, Supplier<HeavenException> late) {
            this.end = timeout == null ? null : client.clock.nanos() + timeout.toNanos();
            this.late = late;
        }

        /** Take note of an answer, which must have a state. */
        void saw(Sandbox box) {
            if (first == null) first = box;
            // One that pauses, stops or is deleted has run, and so has one in a later run. An answer that is not clear rules nothing out.
            unused &= box.run() != null && box.run().equals(first.run()) && box.id().equals(first.id())
                    && ("queued".equals(box.state()) || "starting".equals(box.state()));
            if (box.state() == null) throw HeavenException.unusable("what the sandbox is doing");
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
            if (end == null) return Contract.MAX_WAIT_SECONDS;
            long left = Duration.ofNanos(end - client.clock.nanos()).minusSeconds(1).toSeconds();
            return (int) Math.max(0, Math.min(Contract.MAX_WAIT_SECONDS, left));
        }

        /** The hold for a request that begins now. */
        int begin() {
            last = client.clock.nanos();
            return hold();
        }

        /**
         * Read again. A read that Heaven holds goes at once, but no sooner
         * than a poll after the read before it. {@code request} gets the
         * fields to send.
         */
        Map<String, Object> read(Function<Map<String, Object>, Contract.Request> request) {
            left();
            long pause = POLL;
            if (hold() > 0) pause = last == null ? 0 : POLL - (client.clock.nanos() - last);
            if (pause > 0) client.pause(atMost(Duration.ofNanos(pause)), null);
            left();
            return send(request);
        }

        /**
         * Read now, held for as long as the wait allows. The read is part of a
         * wait that has begun, so it outlasts a lost connection.
         */
        Map<String, Object> send(Function<Map<String, Object>, Contract.Request> request) {
            int hold = begin();
            var call = new Heaven.Call(request.apply(held(hold)));
            call.hold = hold;
            call.wait = this;
            call.reconnect = Heaven.RECONNECT;
            return Fields.map(client.send(call));
        }

        /** Sleep for up to {@code d}, and no longer than the wait. */
        void pause(Duration d) {
            if (!d.isNegative() && !d.isZero()) client.pause(atMost(d), null);
        }
    }

    /** The field that has Heaven hold an answer for up to {@code seconds}. For 0 there is none. */
    static Map<String, Object> held(int seconds) {
        return Fields.of("wait_seconds", seconds > 0 ? seconds : null);
    }

    Map<String, Object> read(Contract.Request request) {
        return client.send(request, null);
    }

    /**
     * Make a new sandbox and wait for it to run. If it does not, delete it.
     * Otherwise it could go on or start later, and cost money unnoticed.
     *
     * <p>With a key of the caller's, Heaven can answer the sandbox of an
     * earlier request, with work in it. Only one that never ran is deleted
     * then, however the wait ends.
     */
    Sandbox begin(Contract.Request request, SandboxOptions options) {
        var box = accepted(request, options);
        if (!options.wait) return box;
        var wait = new Wait(options.timeoutOr(DEFAULT_WAIT), null);
        try {
            return box.follow(wait);
        } catch (RuntimeException e) {
            if (e instanceof SandboxFailedException ended && List.of("deleted", "failed").contains(ended.state())) throw e;
            if (options.idempotencyKey != null && !wait.unused) throw kept(box, e, "an earlier request with this key can have made it, with work in it by now");
            abandon(box, e);
            if (e instanceof SandboxTimeoutException late) {
                throw new SandboxTimeoutException(late.sandbox(), null, "The sandbox did not start in time, so it was deleted. "
                        + "Set a longer timeout, or use wait(false) to keep it in the queue.");
            }
            throw e;
        }
    }

    /** Ask for a new sandbox and return it as Heaven accepted it. An interrupt still waits a moment to learn which one it is. */
    private Sandbox accepted(Contract.Request request, SandboxOptions options) {
        var call = new Heaven.Call(request).key(options.idempotencyKey);
        call.needsReceipt = options.wait;
        var answer = Fields.map(client.send(call));
        if (Fields.str(answer, "sandbox") == null || Fields.str(answer, "state") == null) throw call.lacks("which sandbox it made");
        var box = new Sandbox(this, answer, "running");
        // Heaven names the run that this began. Without it, it is not known what was made, so nothing is deleted.
        if (options.wait && box.waiting() && box.run() == null) {
            throw call.lacks("which run of sandbox " + box.id() + " to wait for").leaving(box, "The sandbox can run and cost money.");
        }
        return box;
    }

    /** Wait for a new sandbox that others can already have found by its name. Whatever happens, it stays. */
    private static Sandbox shared(Sandbox box, Duration timeout) {
        try {
            return box.waitFor(timeout);
        } catch (RuntimeException e) {
            throw kept(box, e, "others can already use it");
        }
    }

    /** Why the wait for a sandbox ended that is not deleted, with the sandbox. */
    private static RuntimeException kept(Sandbox box, RuntimeException e, String why) {
        String kept = "Sandbox " + box.id() + " was not deleted, because " + why + ". It can still start or run, and cost money. "
                + "Use this error's sandbox() to go on waiting for it, or to delete it.";
        if (e instanceof SandboxFailedException) return e; // It says how the sandbox ended, and has it.
        if (e instanceof SandboxTimeoutException late) return new SandboxTimeoutException(late.sandbox(), null, "The sandbox did not start in time. " + kept);
        return e instanceof HeavenException error ? error.leaving(box, kept) : e;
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
     *
     * <p>When Heaven cannot be reached for a while after it accepted the
     * sandbox, the wait goes on with the same sandbox for up to 5 minutes,
     * within the timeout. Nothing is created twice. Interrupting your thread
     * deletes the new sandbox too.
     *
     * <p>With {@link SandboxOptions#idempotencyKey(String)}, this can find the
     * sandbox of an earlier request that has run since. That one is never
     * deleted, however the wait for it ends, and
     * {@link HeavenException#sandbox()} has it. One that is still queued or
     * starting is deleted as above.
     */
    public Sandbox create(SandboxOptions options) {
        return begin(Contract.createRequest(options.all()), options);
    }

    /** The sandbox with this name, or a new one with the project's defaults. See {@link #getOrCreate(String, SandboxOptions)}. */
    public SandboxGetOrCreate getOrCreate(String name) {
        return getOrCreate(name, new SandboxOptions());
    }

    /**
     * The sandbox with this name, or a new one if the project has none:
     *
     * <pre>{@code
     * var web = api.getOrCreate("web", new SandboxOptions().size("small"));
     * var box = web.sandbox().waitFor(); // Someone else's can still be starting.
     * if (box.state().equals("paused")) box = box.resume();
     * if (box.state().equals("stopped")) box = box.start();
     * }</pre>
     *
     * <p>One that is there stays as it is: {@code options} do not change it,
     * and it is not started or waited for. When two programs ask at once, one
     * creates it and the other finds it.
     *
     * <p>This never deletes a sandbox, not even one that it just created:
     * others can find it by its name as soon as Heaven has accepted it. This
     * is unlike {@link #create(SandboxOptions)}. It waits for a new one in the
     * same way, unless you set {@code wait(false)}. When that wait fails, takes
     * too long or is interrupted, the sandbox can still start or run, and cost
     * money. {@link HeavenException#sandbox()} has it, to wait for it again or
     * to delete it. When even the answer to the create was lost, call this
     * again to find it.
     *
     * <p>Do not put the sandbox in a try-with-resources block, which deletes
     * it at the end, with everything that others have in it.
     */
    public SandboxGetOrCreate getOrCreate(String name, SandboxOptions options) {
        var fields = options.all();
        if (!name.equals(fields.getOrDefault("name", name))) throw new IllegalArgumentException("The options have another name. Nothing was sent.");
        fields.put("name", name);
        try {
            return new SandboxGetOrCreate(named(name), false);
        } catch (HeavenException e) {
            if (!e.code().equals("not_found")) throw e;
        }
        Sandbox made;
        try {
            made = accepted(Contract.createRequest(fields), options);
        } catch (HeavenException taken) {
            if (!taken.code().equals("name_taken")) throw taken;
            try {
                return new SandboxGetOrCreate(named(name), false);
            } catch (HeavenException e) {
                // A snapshot can have the name, or the sandbox is gone again.
                if (e.code().equals("not_found")) throw taken;
                e.addSuppressed(taken);
                throw e;
            }
        }
        return new SandboxGetOrCreate(options.wait ? shared(made, options.timeoutOr(DEFAULT_WAIT)) : made, true);
    }

    /** A sandbox by its name. An ID also finds a deleted one, which is never what a name is for. */
    private Sandbox named(String name) {
        var box = get(name);
        if (!name.equals(box.name())) throw new IllegalArgumentException("'" + name + "' is the ID of a sandbox. Use get() to read it.");
        return box;
    }

    /** Read a sandbox by its ID or name. */
    public Sandbox get(String sandbox) {
        return new Sandbox(this, read(Contract.statusRequest(sandbox, Map.of())), null);
    }

    /** Read one run of a sandbox, such as one that you started before your program restarted. */
    public Sandbox getRun(String run) {
        return new Sandbox(this, read(Contract.runRequest(run, Map.of())), null);
    }

    /**
     * Find a command again by a {@link SandboxJob#reference()}, from any
     * program with a key to the project. This never runs it again. To go on
     * with its output:
     *
     * <pre>{@code
     * var saved = SandboxJobReference.fromJson(json);
     * api.attach(saved).stream(saved.after(), chunk -> System.out.print(chunk.stdout()));
     * }</pre>
     *
     * <p>This reads only the command, so a project key needs the
     * {@code result} permission and not {@code status}. The command has a
     * {@link SandboxJob#sandboxId()}, and its {@link SandboxJob#sandbox()}
     * throws. To see or change the sandbox, read it with
     * {@code api.get(job.sandboxId())}, which needs {@code status}.
     */
    public SandboxJob attach(SandboxJobReference reference) {
        var answer = readJob(Contract.resultRequest(reference.sandbox(), reference.job(), Map.of()), reference.job());
        // The ID stays, while another sandbox can get a name that someone put in the reference.
        String id = Fields.str(answer, "sandbox");
        return new SandboxJob(new SandboxJob.Home(this, id == null ? reference.sandbox() : id, null), answer, new Stdin(false));
    }

    /** Read a command, or say in the error which one it was. */
    Map<String, Object> readJob(Contract.Request request, String job) {
        try {
            return read(request);
        } catch (HeavenException e) {
            e.about(null, job);
            throw e;
        }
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
        return iterate(states, labels).toList();
    }

    /** Go through the project's sandboxes, newest first, without the deleted ones. */
    public SandboxPages<Sandbox> iterate() {
        return iterate(null, null);
    }

    /**
     * Go through the project's sandboxes as {@link #list(Collection, Map)}
     * lists them, and read each page only when the loop gets there.
     */
    public SandboxPages<Sandbox> iterate(Collection<String> states, Map<String, String> labels) {
        Map<String, Object> query = new LinkedHashMap<>();
        if (states != null) query.put("state", String.join(",", states));
        if (labels != null) {
            query.put("label", labels.entrySet().stream().map(l -> l.getKey() + ":" + l.getValue()).collect(Collectors.joining(",")));
        }
        query.put("limit", Contract.MAX_PAGE);
        return new SandboxPages<>(cursor -> {
            var fields = new LinkedHashMap<>(query);
            fields.put("cursor", cursor);
            var answer = read(Contract.listRequest(fields));
            return SandboxPages.Page.of(Fields.rows(answer, "sandboxes").stream().map(box -> new Sandbox(this, box, null)).toList(),
                    answer, "next_cursor");
        });
    }

    /** Read the project and what this key may do in it ({@code actions}). */
    public Map<String, Object> project() {
        return read(Contract.projectInfoRequest());
    }

    /**
     * Read the project's credit, in millionths of a US dollar.
     * {@code cap_micros} is null without a spending cap.
     */
    public Map<String, Object> wallet() {
        return read(Contract.walletRequest());
    }

    /** List the project's snapshots. */
    public List<Map<String, Object>> snapshots() {
        return new SandboxPages<Map<String, Object>>(cursor -> {
            var fields = new LinkedHashMap<String, Object>();
            fields.put("cursor", cursor);
            var answer = read(Contract.snapshotsRequest(fields));
            return SandboxPages.Page.of(Fields.rows(answer, "snapshots"), answer, "next_cursor");
        }).stream().toList();
    }

    /**
     * Delete a snapshot. Sandboxes that started from it keep their disks. Its
     * name cannot be used again.
     */
    public Map<String, Object> deleteSnapshot(String name) {
        return deleteSnapshot(name, new SandboxOptions());
    }

    /** Delete a snapshot. Takes only {@code idempotencyKey}. */
    public Map<String, Object> deleteSnapshot(String name, SandboxOptions options) {
        options.only();
        return client.send(Contract.deleteSnapshotRequest(name), options.idempotencyKey);
    }
}
