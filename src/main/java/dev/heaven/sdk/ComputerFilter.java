package dev.heaven.sdk;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Which Computers {@link Computers#list} answers. Filters narrow the list
 * together; an empty filter is every Computer you may see.
 *
 * <pre>{@code
 * ComputerFilter.builder().pool("web").states("failed", "stopped").build()
 * }</pre>
 */
public final class ComputerFilter {
    /** Every Computer you may see. */
    public static final ComputerFilter ALL = builder().build();

    private final Map<String, Object> query;

    private ComputerFilter(Map<String, Object> query) {
        this.query = Map.copyOf(query);
    }

    public static Builder builder() {
        return new Builder();
    }

    Map<String, Object> query() {
        return query;
    }

    @Override
    public String toString() {
        return "ComputerFilter" + query;
    }

    public static final class Builder {
        private final Map<String, Object> q = new LinkedHashMap<>();

        private Builder() {}

        /** Only those in this pool, by name or ID. */
        public Builder pool(String pool) {
            return put("pool", pool);
        }

        /** Only those with this tag. */
        public Builder tag(String tag) {
            return put("tag", tag);
        }

        /** Only those whose names match this glob, such as {@code web-*}. */
        public Builder pattern(String glob) {
            return put("pattern", glob);
        }

        /** Only those in any of these states, such as {@code running} or {@code failed}. */
        public Builder states(String... states) {
            List<String> l = new ArrayList<>(List.of(states));
            if (l.isEmpty()) {
                q.remove("states");
                return this;
            }
            q.put("states", List.copyOf(l));
            return this;
        }

        /** Only those shared with you ({@code true}), or not ({@code false}). */
        public Builder shared(boolean shared) {
            q.put("shared", shared);
            return this;
        }

        /** An organization's Computers you may reach, by name or ID. */
        public Builder organization(String organization) {
            return put("organization", organization);
        }

        private Builder put(String key, String value) {
            if (value == null) q.remove(key);
            else q.put(key, value);
            return this;
        }

        public ComputerFilter build() {
            return new ComputerFilter(q);
        }
    }
}
