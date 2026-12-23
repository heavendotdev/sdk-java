package dev.heaven.sdk;

import java.util.Map;

/**
 * The commands of a sandbox, to find one again. Use {@link Sandbox#jobs()}.
 * Nothing here runs a command, and {@link Sandbox#exec} starts one.
 *
 * <pre>{@code
 * for (var found : box.jobs().list()) System.out.println(found.submittedAt() + " " + found.id());
 * box.jobs().get(id, after).stream(chunk -> System.out.print(chunk.stdout()));
 * }</pre>
 */
public final class SandboxJobs {
    private final Sandbox sandbox;

    SandboxJobs(Sandbox sandbox) {
        this.sandbox = sandbox;
    }

    /**
     * The sandbox's commands of the last 90 days, newest first, also when it
     * is stopped or paused. A project key needs the {@code logs} permission.
     */
    public SandboxPages<SandboxJobSummary> list() {
        return new SandboxPages<>(cursor -> {
            var answer = sandbox.api.read(Contract.jobsRequest(sandbox.id(), Fields.of("cursor", cursor, "limit", Contract.MAX_PAGE)));
            var jobs = Fields.rows(answer, "jobs").stream()
                    .map(row -> Fields.whole(row, Contract.JobSummary::from, r -> true, "the ID and time of each command, and whether its output expired"))
                    .map(job -> new SandboxJobSummary(job.job(), job.submittedAt(), job.expired())).toList();
            return SandboxPages.Page.of(jobs, answer, "next_cursor");
        });
    }

    /** Find a command again by its ID, from its first output on. See {@link #get(String, String)}. */
    public SandboxJob get(String id) {
        return get(id, null);
    }

    /**
     * Find a command again by its ID, and go on after the output that you are
     * done with. This never runs it again. {@code after} is the
     * {@link SandboxJob#next()} of that output. Null or "" is the start.
     *
     * <p>{@link SandboxJob#stream(java.util.function.Consumer)} and
     * {@link SandboxJob#reference()} of this job begin after {@code after}.
     * {@link SandboxJob#waitFor()} still has all of the output.
     *
     * <p>A project key needs the {@code result} permission. A program that
     * has not read the sandbox uses {@link Sandboxes#attach}.
     */
    public SandboxJob get(String id, String after) {
        return sandbox.readJob(Contract.resultRequest(sandbox.id(), id, Map.of()), id, after);
    }
}
