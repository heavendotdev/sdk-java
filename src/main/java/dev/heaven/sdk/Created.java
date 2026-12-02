package dev.heaven.sdk;

/**
 * A create and what its operation came to: {@link Computers#createAndWait}.
 *
 * @param accepted the create's answer: the Computer's name, ssh destination,
 *     website and request ID
 * @param operation the create's operation as it was when the wait ended;
 *     still {@code accepted} if the deadline came first
 */
public record Created(Accepted accepted, ComputerOperation operation) {

    /** Whether the Computer was created. */
    public boolean ok() {
        return operation.ok();
    }

    /** Whether the create reached a final state before the deadline. */
    public boolean done() {
        return operation.done();
    }

    /** The new Computer's name. */
    public String name() {
        return accepted.name();
    }

    /** The new Computer's stable ID, from the accepted create. */
    public String computerId() {
        return accepted.operation().computerId();
    }
}
