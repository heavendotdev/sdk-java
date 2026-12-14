package dev.heaven.sdk;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;

/** A command snapshot. A nonzero exit code is a normal result. */
public final class SandboxJob {
    private final Sandbox sandbox;
    private final Map<String, Object> data;

    SandboxJob(Sandbox sandbox, Map<String, Object> data) {
        this.sandbox = sandbox;
        this.data = data;
        Objects.requireNonNull(job(), "Missing job ID");
    }

    /** Stable command ID. */
    public String job() { return Fields.str(data, "job"); }

    /** Whether the command is still in progress. */
    public boolean pending() { return Boolean.TRUE.equals(data.get("pending")); }

    /** Exit code, or null while the job is running. */
    public Integer exitCode() { return Fields.integerOrNull(data, "exit_code"); }

    /** Combined output as bytes. */
    public byte[] output() { return Base64.getDecoder().decode(Fields.text(data, "output")); }

    /** Combined output as UTF-8. */
    public String text() { return new String(output(), StandardCharsets.UTF_8); }

    /** Wait by job ID without submitting another command. */
    public SandboxJob waitFor(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        SandboxJob current = this;
        while (current.pending()) {
            var query = Map.<String, Object>of("sandbox", sandbox.id(), "job", job());
            current = new SandboxJob(sandbox, sandbox.api.get("result", query, sandbox.api.pause(deadline, job())));
        }
        if (current.exitCode() == null) throw Sandboxes.failed("sandbox_failed", "Job ended without an exit code", job());
        return current;
    }
}
