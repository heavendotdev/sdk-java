package dev.heaven.sdk;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * Results that come in pages. A loop reads the next page when it gets there,
 * so one that ends early reads no more than it needs:
 *
 * <pre>{@code
 * for (var entry : box.fs().list("/work")) System.out.println(entry.path());
 * }</pre>
 *
 * <p>Nothing is sent before the first result is asked for, and every loop
 * begins at the start again. When a page cannot be read, the loop throws a
 * {@link HeavenException}. Ask the same iterator again to go on from that page.
 */
public final class SandboxPages<T> implements Iterable<T> {
    /** One answer. {@code next} asks for the one after it, or is null at the end. */
    record Page<T>(List<T> items, String next) {
        /** The page of an answer that has its cursor in the first of {@code names} that is not absent, null or empty. Without any it is the last. */
        static <T> Page<T> of(List<T> items, Map<String, Object> answer, String... names) {
            for (String name : names) {
                Object next = answer.get(name);
                if (next != null && !(next instanceof String)) throw HeavenException.unusable("where the next page begins");
                if (next != null && !"".equals(next)) return new Page<>(items, (String) next);
            }
            return new Page<>(items, null);
        }
    }

    private final Function<String, Page<T>> read;

    SandboxPages(Function<String, Page<T>> read) {
        this.read = read;
    }

    @Override
    public Iterator<T> iterator() {
        return new Iterator<>() {
            private Iterator<T> page = Collections.emptyIterator();
            private final Set<String> cursors = new HashSet<>();
            private String cursor;
            private boolean last;

            @Override
            public boolean hasNext() {
                // A page can be empty and still have one after it.
                while (!page.hasNext() && !last) {
                    var answer = read.apply(cursor);
                    // With a cursor that comes back, this would go round forever.
                    if (answer.next() != null && !cursors.add(answer.next())) throw HeavenException.unusable("where the next page begins");
                    page = answer.items().iterator();
                    cursor = answer.next();
                    last = cursor == null;
                }
                return page.hasNext();
            }

            @Override
            public T next() {
                if (!hasNext()) throw new NoSuchElementException();
                return page.next();
            }
        };
    }

    /** The results as a stream, which reads each page when it gets there. */
    public Stream<T> stream() {
        return StreamSupport.stream(spliterator(), false);
    }

    /** Read every page. */
    public List<T> toList() {
        var all = new ArrayList<T>();
        for (T item : this) all.add(item);
        return all;
    }
}
