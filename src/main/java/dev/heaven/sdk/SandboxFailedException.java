package dev.heaven.sdk;

import java.util.Map;

/** A change or a command ended without its result. */
public final class SandboxFailedException extends HeavenException {
    private static final long serialVersionUID = 1L;

    private final transient Sandbox sandbox;
    private final transient SandboxJob command;

    SandboxFailedException(Sandbox sandbox, String goal) {
        super("sandbox_failed", "Sandbox " + sandbox.id() + " is " + sandbox.state() + ", not " + goal + "."
                + (sandbox.reason() == null ? "" : " " + sandbox.reason().message()), null, Map.of("state", sandbox.state()), null);
        about(sandbox.run(), null);
        this.sandbox = sandbox;
        this.command = null;
    }

    SandboxFailedException(SandboxJob command) {
        super("job_failed", "Command " + command.id() + " has no exit code. "
                + (command.reason() == null ? "Its state is " + command.state() + "." : command.reason().message()),
                null, Map.of("state", command.state()), null);
        about(null, command.id());
        this.sandbox = command.home().box();
        this.command = command;
    }

    /** The sandbox as it ended, or null for a command from {@link Sandboxes#attach}. */
    @Override
    public Sandbox sandbox() { return sandbox; }

    /** The command as it ended, or null when the change to the sandbox failed. */
    public SandboxJob command() { return command; }
}
