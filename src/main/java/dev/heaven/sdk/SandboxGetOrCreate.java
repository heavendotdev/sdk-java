package dev.heaven.sdk;

/**
 * What {@link Sandboxes#getOrCreate} found or created.
 *
 * @param sandbox the sandbox with that name
 * @param created true when this call created it. False when it was there
 *     before, in whatever state it is.
 */
public record SandboxGetOrCreate(Sandbox sandbox, boolean created) {}
