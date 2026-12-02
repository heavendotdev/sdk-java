package dev.heaven.sdk;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reading decoded JSON leniently: a missing or mistyped field is absent. */
final class Fields {
    private Fields() {}

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    static Map<String, Object> map(Map<String, Object> m, String key) {
        return map(m.get(key));
    }

    static List<Object> list(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (!(v instanceof List<?> l)) return List.of();
        return Collections.unmodifiableList(new ArrayList<>(l));
    }

    static List<String> strings(Map<String, Object> m, String key) {
        List<String> out = new ArrayList<>();
        for (Object o : list(m, key)) {
            if (o instanceof String s) out.add(s);
        }
        return List.copyOf(out);
    }

    /** The string at {@code key}, or null. */
    static String str(Map<String, Object> m, String key) {
        return m.get(key) instanceof String s ? s : null;
    }

    /** The string at {@code key}, or "". */
    static String text(Map<String, Object> m, String key) {
        String s = str(m, key);
        return s == null ? "" : s;
    }

    static long number(Map<String, Object> m, String key, long otherwise) {
        return m.get(key) instanceof Number n ? n.longValue() : otherwise;
    }

    static Integer integerOrNull(Map<String, Object> m, String key) {
        return m.get(key) instanceof Number n ? Integer.valueOf(n.intValue()) : null;
    }

    /** A read-only copy that keeps the order. */
    static Map<String, Object> frozen(Map<String, Object> m) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(m));
    }
}
