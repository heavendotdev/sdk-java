package dev.heaven.sdk;

/**
 * How far the open input of a command is.
 *
 * @param offset how many bytes the command has for certain. Once the input is
 *     closed it can have more: a command that has ended does not say.
 * @param closed true once the command takes no more: its input was ended, it
 *     closed its input or ended itself, or it was started without
 *     {@code stdinOpen}
 */
public record SandboxStdin(long offset, boolean closed) {}
