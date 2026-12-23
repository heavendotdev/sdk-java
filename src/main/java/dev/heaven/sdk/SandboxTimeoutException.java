package dev.heaven.sdk;

import java.util.Map;

/**
 * The wait ended first. Heaven carries on, so you can call {@code waitFor}
 * again on {@link #sandbox()}, or on {@link #command()} for a command.
 */
public final class SandboxTimeoutException extends HeavenException {
    private static final long serialVersionUID = 1L;

    private final transient Sandbox sandbox;
    private final transient SandboxJob command;

    SandboxTimeoutException(Sandbox sandbox, SandboxJob command) {
        this(sandbox, command, "The wait ended before the work did. The work carries on. Call waitFor() on this error's "
                + (command == null ? "sandbox()" : "command()") + " to go on waiting.");
    }

    SandboxTimeoutException(Sandbox sandbox, SandboxJob command, String message) {
        super("timeout", message, null, Map.of(), null);
        about(sandbox == null ? null : sandbox.run(), command == null ? null : command.id());
        this.sandbox = sandbox;
        this.command = command;
    }

    /** The sandbox as it was last seen, or null for a command from {@link Sandboxes#attach}. */
    @Override
    public Sandbox sandbox() { return sandbox; }

    /** The command as it was last seen, or null when the wait was for the sandbox. */
    public SandboxJob command() { return command; }
}
