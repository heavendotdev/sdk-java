package dev.heaven.sdk;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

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

    /** The objects in the list that an answer is about. Without the list it is no answer. */
    static List<Map<String, Object>> rows(Map<String, Object> answer, String key) {
        if (!(answer.get(key) instanceof List<?> l)) throw HeavenException.unusable("the " + key);
        return l.stream().map(Fields::map).toList();
    }

    /**
     * An answer as the contract has it, for calls that no older Heaven has:
     * it could leave out a field that is required now. {@code whole} says
     * whether the answer has what the caller needs.
     */
    static <T> T whole(Object answer, Function<Object, T> from, Predicate<T> whole, String what) {
        T read = wholeOrNull(answer, from, whole);
        if (read == null) throw HeavenException.unusable(what);
        return read;
    }

    /** The same, or null for an answer that is not whole. */
    static <T> T wholeOrNull(Object answer, Function<Object, T> from, Predicate<T> whole) {
        try {
            T read = from.apply(answer);
            return read != null && whole.test(read) ? read : null;
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    /** Names and values for a request, which leaves out those that are null. */
    static Map<String, Object> of(Object... pairs) {
        var fields = new LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) fields.put((String) pairs[i], pairs[i + 1]);
        return fields;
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

    static Long longOrNull(Map<String, Object> m, String key) {
        return m.get(key) instanceof Number n ? Long.valueOf(n.longValue()) : null;
    }

    static Integer integerOrNull(Map<String, Object> m, String key) {
        return m.get(key) instanceof Number n ? Integer.valueOf(n.intValue()) : null;
    }

    /** A read-only copy that keeps the order. */
    static Map<String, Object> frozen(Map<String, Object> m) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(m));
    }
}
