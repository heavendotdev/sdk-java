package dev.heaven.sdk;

/**
 * A command in the list of a sandbox. It never says what was run.
 *
 * @param id the ID of the command, for {@link SandboxJobs#get(String)}
 * @param submittedAt when Heaven received the command, as an RFC 3339 time
 * @param expired whether the command is so old that Heaven no longer keeps
 *     its output. To read one throws {@code not_found}.
 */
public record SandboxJobSummary(String id, String submittedAt, boolean expired) {}
