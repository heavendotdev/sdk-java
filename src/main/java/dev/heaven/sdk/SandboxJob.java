package dev.heaven.sdk;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.function.Consumer;

/** A command as it was when it was read. */
public final class SandboxJob {
    /** The sandbox that a command runs in. {@code box} is null when only the command was read. */
    record Home(Sandboxes api, String id, Sandbox box) {
        Home(Sandbox box) {
            this(box.api, box.id(), box);
        }
    }

    private final Home home;
    private final Map<String, Object> status;
    private final byte[] stdout;
    private final byte[] stderr;
    /** The output as text, when a read of many decoded it. */
    private final String stdoutText;
    private final String stderrText;
    private final boolean truncated;
    /** The command's input, which every read that came from this one shares. */
    private final Stdin stdin;
    /** The cursor of the last output that the caller has from before, or null. */
    private final String from;

    SandboxJob(Home home, Map<String, Object> status, Stdin stdin) {
        this(home, status, stdin, null);
    }

    SandboxJob(Home home, Map<String, Object> status, Stdin stdin, String from) {
        this(home, status, output(status, "stdout"), output(status, "stderr"), null, null,
                Boolean.TRUE.equals(status.get("truncated")), stdin, from);
    }

    private SandboxJob(Home home, Map<String, Object> status, byte[] stdout, byte[] stderr, String stdoutText,
            String stderrText, boolean truncated, Stdin stdin, String from) {
        this.stdin = stdin;
        this.from = from;
        this.home = home;
        this.status = status;
        this.stdout = stdout;
        this.stderr = stderr;
        this.stdoutText = stdoutText;
        this.stderrText = stderrText;
        this.truncated = truncated;
    }

    private static byte[] output(Map<String, Object> status, String name) {
        return Contract.decoded(Fields.text(status, name), Fields.str(status, "encoding"));
    }

    /**
     * The sandbox it runs in, as it was before the command. For a command
     * from {@link Sandboxes#attach} this throws an
     * {@link IllegalStateException}, because only the command was read. Read
     * the sandbox then with {@code api.get(job.sandboxId())}, which needs the
     * {@code status} permission. This never sends anything.
     */
    public Sandbox sandbox() {
        if (home.box() == null) {
            throw new IllegalStateException("Only command " + id() + " was read, not its sandbox. Read that with get(job.sandboxId()), which needs the status permission.");
        }
        return home.box();
    }

    /** The ID of the sandbox it runs in. */
    public String sandboxId() { return home.id(); }

    Home home() { return home; }

    /** The ID of this command. */
    public String id() { return Fields.str(status, "job"); }

    /**
     * running, finished, cancelled (also when the sandbox was stopped) or
     * unknown, which means that Heaven lost the result. It never runs the
     * command again.
     */
    public String state() { return Fields.str(status, "state"); }

    /**
     * Why the command ended, if the exit code does not say, or null. Its code
     * is {@code out_of_memory}, {@code sandbox_stopped}, {@code result_lost}
     * or {@code execution_timeout}.
     */
    public SandboxReason reason() { return SandboxReason.from(status); }

    /**
     * Set once the command has ended, or null. A cancelled command has one
     * too, such as 143, or 0 when it ended well on the signal, also at its
     * {@code executionTimeoutSeconds}. So look at {@link #state()} before you
     * take 0 for success.
     */
    public Integer exitCode() { return Fields.integerOrNull(status, "exit_code"); }

    /** What the command printed. Bytes that are not text are replaced. */
    public String stdout() { return stdoutText != null ? stdoutText : new String(stdout, StandardCharsets.UTF_8); }

    /** What the command printed as errors. Bytes that are not text are replaced. */
    public String stderr() { return stderrText != null ? stderrText : new String(stderr, StandardCharsets.UTF_8); }

    /** What the command printed, byte for byte. */
    public byte[] stdoutRaw() { return stdout.clone(); }

    /** What the command printed as errors, byte for byte. */
    public byte[] stderrRaw() { return stderr.clone(); }

    /**
     * True when some of the output is missing. Heaven keeps the first 2 MiB
     * and the last 6 MiB of a command, and {@code exec} reads all of that.
     */
    public boolean truncated() { return truncated; }

    /**
     * Pass it to {@link Sandbox#logs} or {@link #stream} to read only what
     * comes after this. It counts bytes, so it can be in the middle of a
     * character: see {@link #reference(String)}.
     */
    public String next() { return Fields.str(status, "next"); }

    boolean waiting() { return state() != null && Contract.JOB_WAITING.contains(state()); }

    int size() { return stdout.length + stderr.length; }

    /** What Heaven says the command has printed in all, or null. */
    Long printed() {
        Long out = Fields.longOrNull(status, "stdout_bytes");
        Long err = Fields.longOrNull(status, "stderr_bytes");
        return out == null || err == null ? null : out + err;
    }

    /** The same command as a later answer has it. */
    SandboxJob now(Map<String, Object> status) {
        return new SandboxJob(home, status, stdin, from);
    }

    /** This read with its text decoded by {@code text}, which keeps a character that the read cut in two. */
    SandboxJob decoded(Utf8 out, Utf8 err, boolean last) {
        return new SandboxJob(home, status, stdout, stderr, out.decode(stdout, last), err.decode(stderr, last), truncated, stdin, from);
    }

    /** The last of several reads, with the output of all of them. */
    SandboxJob joined(byte[] stdout, byte[] stderr, boolean truncated) {
        return new SandboxJob(home, status, stdout, stderr, null, null, truncated, stdin, from);
    }

    /** Wait until the command ends, however long that takes. See {@link #waitFor(Duration)}. */
    public SandboxJob waitFor() {
        return waitFor(null);
    }

    /**
     * Wait up to {@code timeout} until the command ends. A
     * {@link SandboxTimeoutException}, or interrupting the thread, ends the
     * wait and leaves the command running. After a lost connection the wait
     * goes on for up to 5 minutes. Output longer than one answer carries is
     * read whole, up to what Heaven keeps.
     *
     * <p>A cancelled command is returned too, also with exit code 0 when it
     * ended well on the signal. It succeeded only if {@link #state()} is
     * {@code finished} and {@link #exitCode()} is 0. A command without an exit
     * code throws a {@link SandboxFailedException}.
     */
    public SandboxJob waitFor(Duration timeout) {
        return finish(home.api().new Wait(timeout, null));
    }

    /** Wait for the end, read all the output if one answer did not hold it, and check the exit code. */
    SandboxJob finish(Sandboxes.Wait wait) {
        var job = follow(wait);
        if (job.truncated()) job = job.whole(wait);
        return job.checked();
    }

    /** Wait until the command has ended. */
    SandboxJob follow(Sandboxes.Wait wait) {
        SandboxJob job = this;
        try {
            while (job.waiting()) {
                var seen = job;
                wait.late = () -> new SandboxTimeoutException(home.box(), seen);
                job = now(wait.read(fields -> Contract.resultRequest(home.id(), id(), fields)));
            }
        } catch (HeavenException e) {
            e.about(null, id());
            throw e;
        }
        return job;
    }

    SandboxJob checked() {
        if (exitCode() == null) throw new SandboxFailedException(this);
        return this;
    }

    /**
     * One answer has up to 1 MiB of a command's output. While its sandbox
     * runs, the logs have up to 8 MiB. If they cannot be read, this result
     * says that some output is missing.
     */
    private SandboxJob whole(Sandboxes.Wait wait) {
        try {
            var every = new Follow(this, null, wait).collect(null, null);
            return every.size() > size() ? every : this;
        } catch (HeavenException e) {
            if ("interrupted".equals(e.code())) throw e;
            return this;
        }
    }

    /**
     * Follow the output until the command ends, from its start, or from the
     * cursor that you gave {@link SandboxJobs#get(String, String)}.
     */
    public void stream(Consumer<SandboxJob> onOutput) {
        stream(from, onOutput);
    }

    /**
     * Follow the output as the command writes it, until it ends.
     * {@code onOutput} gets a SandboxJob with only what is new, and text that
     * a read cut in two comes whole with the next one. When Heaven no longer
     * has some of the output, {@link #truncated()} says so, on an empty one
     * if nothing else is left. Pass the {@link #next()} of an earlier read as
     * {@code after} to go on from there. Null or "" is the start. The cursor
     * never goes back. After a lost connection it goes on where it was, for up to 5
     * minutes. Interrupt the thread to stop following.
     */
    public void stream(String after, Consumer<SandboxJob> onOutput) {
        var follow = new Follow(this, after, home.api().new Wait(null, null));
        while (true) {
            var chunk = follow.read();
            if (follow.news) onOutput.accept(chunk);
            if (follow.done) return;
            follow.pause();
        }
    }

    /**
     * Where to find this command again, from its first output on, or from the
     * cursor that you gave {@link SandboxJobs#get(String, String)}. Save it as
     * JSON, and pass it to {@link Sandboxes#attach} later or elsewhere.
     */
    public SandboxJobReference reference() {
        return reference(from);
    }

    /**
     * Where to find this command again, from the output after {@code after}
     * on. That is the {@link #next()} of the last output that you are done
     * with. Null or "" is the start. Use the raw bytes for output that another
     * program goes on with. The text would lose a character that is cut in two
     * between them:
     *
     * <pre>{@code
     * job.stream(chunk -> {
     *     System.out.writeBytes(chunk.stdoutRaw());
     *     save(chunk.reference(chunk.next()).toJson());
     * });
     * }</pre>
     */
    public SandboxJobReference reference(String after) {
        return new SandboxJobReference(home.id(), id(), after);
    }

    /** Give the command more input, as UTF-8. The same as {@link #writeStdin(byte[])}. */
    public long writeStdin(String text) {
        return writeStdin(text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Give a command that was started with {@code stdinOpen(true)} more
     * input, of any size. This returns once the command has taken all of it,
     * so it waits while the command is slow to read. It answers how many
     * bytes the command has in all, with the {@code stdin} it started with.
     *
     * <p>When this throws, the command keeps running. Unless the code is one
     * of the three below, write the same data again to go on. The command
     * gets nothing twice. {@link HeavenException#outcomeUnknown()} says
     * whether some of the data may have arrived. Interrupting the thread ends
     * the write in this way too.
     *
     * <p>Threads can share this, and each write arrives whole. Write to one
     * command from one program at a time. An empty write only tells Heaven
     * that you are still there, as {@link #stdinStatus()} does.
     *
     * @throws HeavenException with one of these codes, or that of a request
     *     that failed:
     *     <ul>
     *     <li>{@code stdin_offset}: the command has input that was not
     *         written through this job, as after {@link Sandboxes#attach} or
     *         an {@code exec} with a repeated key. Nothing was sent. Say where
     *         the data begins with {@link #writeStdinAt(long, byte[])}.
     *     <li>{@code stdin_conflict}: an earlier write failed and this is
     *         other data. Any of the failed one can still arrive, so nothing
     *         was sent. Write the same data again first. Or something else
     *         wrote to the command during this write, so some of the data can
     *         be missing.
     *     <li>{@code stdin_closed}: the command takes no more input, as
     *         {@code head -1} does after a line. How much of this data it has
     *         is not known.
     *     </ul>
     */
    public long writeStdin(byte[] data) {
        return writeStdin(data, null);
    }

    /**
     * Give the command more input, and wait up to {@code timeout} until it
     * has taken it. A {@link SandboxTimeoutException} ends only the write.
     */
    public long writeStdin(byte[] data, Duration timeout) {
        return stdin.write(this, null, data, timeout);
    }

    /**
     * Give the command input that begins at byte {@code position} of all its
     * input. A new program goes on with a command in one of two ways:
     *
     * <ul>
     * <li>Write the same input again, from position 0. What the command has
     *     is skipped, without a check that it is the same.
     * <li>Write what follows the {@link SandboxStdin#offset()} that
     *     {@link #stdinStatus()} gives.
     * </ul>
     *
     * <p>{@link #writeStdin(byte[])} goes on after this data. A position after
     * what the command has is refused with {@code stdin_offset}, because it
     * would leave a gap.
     */
    public long writeStdinAt(long position, byte[] data) {
        return writeStdinAt(position, data, null);
    }

    /** The same, and wait up to {@code timeout} until the command has taken the data. */
    public long writeStdinAt(long position, byte[] data, Duration timeout) {
        return stdin.write(this, position, data, timeout);
    }

    /**
     * Ask how much input the command has, and whether it takes more. This
     * also tells Heaven that you are still there, for
     * {@code stdinTimeoutSeconds}. It does not settle a write that failed.
     */
    public SandboxStdin stdinStatus() {
        return stdin.status(this);
    }

    /** End the command's input, and wait up to 5 minutes until Heaven confirms it. See {@link #closeStdin(Duration)}. */
    public void closeStdin() {
        closeStdin(Sandboxes.DEFAULT_WAIT);
    }

    /**
     * End the command's input, as the end of a file does, and wait up to
     * {@code timeout} until Heaven confirms it. Call it only when you have
     * written everything: to give up halfway, {@link #cancel()} the command.
     * After a write that failed it is refused with {@code stdin_conflict},
     * until the same data was written again. When the command has other input
     * than you wrote through this job, it is refused with {@code stdin_offset}.
     * After a {@link SandboxTimeoutException}, call it again. A repeat does
     * nothing.
     */
    public void closeStdin(Duration timeout) {
        stdin.close(this, timeout);
    }

    /** End the command and everything it started, and wait for up to 5 minutes until it has ended. */
    public SandboxJob cancel() {
        return cancel(new SandboxOptions());
    }

    /**
     * End the command and everything it started, and wait until it has
     * ended. What is left after 10 seconds is killed, or at once with
     * {@code force(true)}. A command that had already ended keeps its result.
     * Takes {@code force}, {@code wait}, {@code timeout} and
     * {@code idempotencyKey}.
     */
    public SandboxJob cancel(SandboxOptions options) {
        var fields = options.only(Contract.CANCEL_JOB_FIELDS);
        var wait = home.api().new Wait(options.timeoutOr(Sandboxes.DEFAULT_WAIT), null);
        int hold = options.wait ? wait.begin() : 0;
        fields.putIfAbsent("force", false);
        fields.putAll(Sandboxes.held(hold));
        var call = new Heaven.Call(Contract.cancelJobRequest(home.id(), id(), fields)).key(options.idempotencyKey);
        call.hold = hold;
        SandboxJob job;
        try {
            job = now(Fields.map(home.api().client.send(call)));
        } catch (HeavenException e) {
            e.about(null, id());
            throw e;
        }
        return options.wait ? job.follow(wait) : job;
    }

    @Override
    public String toString() {
        return "SandboxJob{id=" + id() + ", state=" + state() + ", exitCode=" + exitCode() + "}";
    }
}
