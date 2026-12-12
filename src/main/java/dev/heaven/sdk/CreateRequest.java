package dev.heaven.sdk;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One Computer to create ({@code POST /v1/computer/create}).
 *
 * <pre>{@code
 * CreateRequest.builder().name("blog").pool("web").requestId(Heaven.newRequestId()).build()
 * }</pre>
 *
 * <p>Without a pool it uses your default pool. Without a request ID the SDK
 * makes one; choose it yourself to send the same create again after a lost
 * answer ({@link Heaven#newRequestId()}). Fields without a method here take
 * their JSON names from the command reference through {@link Builder#field}.
 * {@code count}, {@code names} and {@code dry_run}, whose answers list
 * several Computers, go through {@code heaven.command("create", ...)}.
 */
public final class CreateRequest {
    private static final Set<String> SEVERAL = Set.of("count", "names", "dry_run");

    private final Map<String, Object> fields;
    private final String requestId;

    private CreateRequest(Map<String, Object> fields, String requestId) {
        this.fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
        this.requestId = requestId;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** The JSON fields sent. */
    public Map<String, Object> fields() {
        return fields;
    }

    /** The request ID it is sent with, or null for one made when it is sent. */
    public String requestId() {
        return requestId;
    }

    /** This request with a request ID: its own, or a new one. */
    CreateRequest withRequestId() {
        return requestId != null ? this : new CreateRequest(fields, Heaven.newRequestId());
    }

    @Override
    public String toString() {
        // setup_script and registry_auth can hold secrets.
        return "CreateRequest{name=" + fields.get("name") + ", pool=" + fields.get("pool") + ", requestId=" + requestId + "}";
    }

    public static final class Builder {
        private final Map<String, Object> f = new LinkedHashMap<>();
        private String requestId;

        private Builder() {}

        /** The new Computer's name: 3 to 58 lowercase letters, digits and hyphens. A prefix of digits followed by a hyphen is reserved for web ports. Omitted, Heaven picks one. */
        public Builder name(String name) {
            return field("name", name);
        }

        /** The pool, by name or ID. Omitted, your default pool. */
        public Builder pool(String pool) {
            return field("pool", pool);
        }

        /** A template from {@code template view}, in place of an image. */
        public Builder template(String template) {
            return field("template", template);
        }

        /** The image for its starting disk. */
        public Builder image(String image) {
            return field("image", image);
        }

        /** Its tags. */
        public Builder tags(String... tags) {
            return field("tags", List.of(tags));
        }

        /** A one-line comment of at most 200 bytes. */
        public Builder comment(String comment) {
            return field("comment", comment);
        }

        /** A shell script for its first boot. */
        public Builder setupScript(String script) {
            return field("setup_script", script);
        }

        /** Whole vCPUs, such as {@code "2"}. */
        public Builder cpu(String cpu) {
            return field("cpu", cpu);
        }

        /** Memory, such as {@code "8GiB"}. */
        public Builder memory(String memory) {
            return field("memory", memory);
        }

        /** Disk, such as {@code "20GB"}. */
        public Builder disk(String disk) {
            return field("disk", disk);
        }

        /**
         * Any other field of {@code create} by its JSON name, such as
         * {@code integrations} or {@code copy}: a String, Number, Boolean,
         * List or Map. Null removes it.
         */
        public Builder field(String name, Object value) {
            if (SEVERAL.contains(name)) {
                throw new IllegalArgumentException("create() makes one Computer; send " + name + " with heaven.command(\"create\", ...).");
            }
            if ("request_id".equals(name)) {
                throw new IllegalArgumentException("Set the request ID with requestId(), not as a field.");
            }
            if (value == null) f.remove(name);
            else f.put(name, value);
            return this;
        }

        /** The request ID, the create's {@code Idempotency-Key} (1 to 128 visible ASCII characters). */
        public Builder requestId(String requestId) {
            this.requestId = requestId == null ? null : Heaven.checkedRequestId(requestId);
            return this;
        }

        public CreateRequest build() {
            return new CreateRequest(f, requestId);
        }
    }
}
