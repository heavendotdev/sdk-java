package dev.heaven.sdk;

/**
 * Something in a sandbox's file system.
 *
 * @param path where it is, an absolute path
 * @param kind file, directory, symlink or other. Heaven can add kinds.
 * @param size its size in bytes. For a folder it is not the size of what is
 *     in it.
 */
public record SandboxEntry(String path, String kind, long size) {}
