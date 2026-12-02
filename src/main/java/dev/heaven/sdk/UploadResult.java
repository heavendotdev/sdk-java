package dev.heaven.sdk;

/**
 * An upload's answer: the file's path in the Computer and the bytes it now
 * holds.
 */
public record UploadResult(String path, long bytes) {}
