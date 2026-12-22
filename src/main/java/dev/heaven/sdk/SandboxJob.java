package dev.heaven.sdk;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.function.Consumer;

/** A command as it was when it was read. */
public final class SandboxJob {
    private final Sandbox sandbox;
    private final Map<String, Object> status;
    private final byte[] stdout;
    private final byte[] stderr;

    SandboxJob(Sandbox sandbox, Map<String, Object> status) {
        this.sandbox = sandbox;
        this.status = status;
        this.stdout = output("stdout");
        this.stderr = output("stderr");
    }

    private byte[] output(String name) {
        String text = Fields.text(status, name);
        return "base64".equals(status.get("encoding")) ? Base64.getDecoder().decode(text) : text.getBytes(StandardCharsets.UTF_8);
    }

    /** The sandbox it runs in. */
    public Sandbox sandbox() { return sandbox; }

    /** The ID of this command. */
    public String id() { return Fields.str(status, "job"); }

    /**
     * running, finished, cancelled or unknown, which means that Heaven lost
     * the result. It never runs the command again.
     */
    public String state() { return Fields.str(status, "state"); }

    /** If there is more to say about the state, or null. */
    public SandboxReason reason() { return SandboxReason.from(status); }

    /** Set once the command has finished, or null. */
    public Integer exitCode() { return Fields.integerOrNull(status, "exit_code"); }

    /** What the command printed. Bytes that are not text are replaced. */
    public String stdout() { return new String(stdout, StandardCharsets.UTF_8); }

    /** What the command printed as errors. Bytes that are not text are replaced. */
    public String stderr() { return new String(stderr, StandardCharsets.UTF_8); }

    /** What the command printed, byte for byte. */
    public byte[] stdoutRaw() { return stdout.clone(); }

    /** What the command printed as errors, byte for byte. */
    public byte[] stderrRaw() { return stderr.clone(); }

    /** True when the output was too long to keep. Its middle is missing. */
    public boolean truncated() { return Boolean.TRUE.equals(status.get("truncated")); }

    /** Pass it to {@link Sandbox#logs} or {@link #stream} to read only what comes after this. */
    public String next() { return Fields.str(status, "next"); }

    boolean waiting() { return "running".equals(state()); }

    /** Wait until the command ends, however long that takes. */
    public SandboxJob waitFor() {
        return waitFor(null);
    }

    /**
     * Wait up to {@code timeout} until the command ends. A
     * {@link SandboxTimeoutException}, or interrupting the thread, ends the
     * wait and leaves the command running.
     */
    public SandboxJob waitFor(Duration timeout) {
        return follow(sandbox.api.new Wait(timeout, null));
    }

    SandboxJob follow(Sandboxes.Wait wait) {
        SandboxJob job = this;
        try {
            while (job.waiting()) {
                var seen = job;
                wait.late = () -> new SandboxTimeoutException(sandbox, seen);
                job = new SandboxJob(sandbox, wait.read(sandbox.jobPath(id())));
            }
        } catch (HeavenException e) {
            e.about(null, id());
            throw e;
        }
        if (job.exitCode() == null) throw new SandboxFailedException(job);
        return job;
    }

    /** Follow the output from its start until the command ends. */
    public void stream(Consumer<SandboxJob> onOutput) {
        stream(null, onOutput);
    }

    /**
     * Follow the output until the command ends. {@code onOutput} gets a
     * SandboxJob with only what is new. Pass the {@link #next()} of an earlier
     * read as {@code after} to go on from there.
     */
    public void stream(String after, Consumer<SandboxJob> onOutput) {
        while (true) {
            var chunk = sandbox.logs(id(), after);
            boolean empty = chunk.stdout.length == 0 && chunk.stderr.length == 0;
            if (!empty) onOutput.accept(chunk);
            // A command that has ended can have more output than one answer holds.
            if (empty && !chunk.waiting()) return;
            after = chunk.next();
            if (chunk.waiting()) sandbox.api.client.pause(Duration.ofMillis(250), null);
        }
    }

    @Override
    public String toString() {
        return "SandboxJob{id=" + id() + ", state=" + state() + ", exitCode=" + exitCode() + "}";
    }
}
