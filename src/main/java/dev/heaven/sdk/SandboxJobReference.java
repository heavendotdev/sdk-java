package dev.heaven.sdk;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Where to find a command again, from any program with a key to its project.
 * It holds no key and no address, and every Heaven SDK reads the same JSON.
 *
 * @param sandbox the ID of the sandbox
 * @param job the ID of the command
 * @param after the {@link SandboxJob#next()} of the last output that you are
 *     done with, or null for all of it
 */
public record SandboxJobReference(String sandbox, String job, String after) {
    public SandboxJobReference {
        Contract.id(sandbox);
        Contract.id(job);
        if (after != null && after.isEmpty()) after = null;
    }

    /** A reference that begins with the first output. */
    public SandboxJobReference(String sandbox, String job) {
        this(sandbox, job, null);
    }

    /** This reference as JSON, such as {@code {"sandbox":"sb_1","job":"j1","after":"12.0"}}. */
    public String toJson() {
        var out = new LinkedHashMap<String, Object>();
        out.put("sandbox", sandbox);
        out.put("job", job);
        if (after != null) out.put("after", after);
        return Json.write(out);
    }

    /** Read what {@link #toJson()} wrote, here or in another SDK. */
    public static SandboxJobReference fromJson(String json) {
        Map<String, Object> in = Fields.map(Json.parse(json));
        // Without a cursor that is there, output would come twice.
        if (in.get("after") != null && Fields.str(in, "after") == null) {
            throw new IllegalArgumentException("The reference's after is not text.");
        }
        return new SandboxJobReference(Fields.str(in, "sandbox"), Fields.str(in, "job"), Fields.str(in, "after"));
    }
}
