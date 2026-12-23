package dev.heaven.sdk;

import java.util.List;

/**
 * What {@link SandboxFs#copyFromLocal} or {@link SandboxFs#copyToLocal},
 * which are {@link Sandbox#upload} and {@link Sandbox#download}, copied.
 *
 * @param files the number of files and links
 * @param skipped sockets, pipes and devices, which cannot be copied
 * @param changed files that a program wrote to during the copy. Check them.
 */
public record SandboxCopy(long files, List<String> skipped, List<String> changed) {
    public SandboxCopy {
        skipped = List.copyOf(skipped);
        changed = List.copyOf(changed);
    }
}
