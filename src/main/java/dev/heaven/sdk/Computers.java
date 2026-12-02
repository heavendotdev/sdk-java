package dev.heaven.sdk;

import java.time.Duration;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;

/** Computers: {@code heaven.computers()}. */
public final class Computers {
    private final Heaven heaven;

    Computers(Heaven heaven) {
        this.heaven = heaven;
    }

    /** Every Computer that matches the filter, in one answer. */
    public ComputerPage list(ComputerFilter filter) {
        return read(filter, 0, null);
    }

    /**
     * One page of at most {@code limit} (1 to 10,000) Computers by name,
     * starting after {@code after} (null for the first page; then the last
     * page's {@link ComputerPage#next()}).
     */
    public ComputerPage list(ComputerFilter filter, int limit, String after) {
        if (limit < 1 || limit > 10_000) throw new IllegalArgumentException("limit is 1 to 10,000.");
        return read(filter, limit, after);
    }

    /** Every Computer that matches the filter, read {@code pageSize} at a time as it is iterated. */
    public Iterable<Computer> all(ComputerFilter filter, int pageSize) {
        if (pageSize < 1 || pageSize > 10_000) throw new IllegalArgumentException("pageSize is 1 to 10,000.");
        return () -> new Iterator<>() {
            private Iterator<Computer> page = List.<Computer>of().iterator();
            private String next;
            private boolean last;

            @Override
            public boolean hasNext() {
                while (!page.hasNext() && !last) {
                    ComputerPage p = read(filter, pageSize, next);
                    page = p.computers().iterator();
                    next = p.next();
                    last = next == null;
                }
                return page.hasNext();
            }

            @Override
            public Computer next() {
                if (!hasNext()) throw new NoSuchElementException();
                return page.next();
            }
        };
    }

    /** {@link #all(ComputerFilter, int)} 100 at a time. */
    public Iterable<Computer> all(ComputerFilter filter) {
        return all(filter, 100);
    }

    private ComputerPage read(ComputerFilter filter, int limit, String after) {
        Map<String, Object> q = new LinkedHashMap<>(filter.query());
        if (limit > 0) q.put("limit", limit);
        if (after != null) q.put("after", after);
        return ComputerPage.fromJson(heaven.call(Heaven.Call.read("/v1/computer/", q)).dataMap());
    }

    /** One Computer by name or ID, with its latest operations. A missing one is {@code not_found}. */
    public ComputerDetails get(String computer) {
        Objects.requireNonNull(computer, "computer");
        return ComputerDetails.fromJson(heaven.call(Heaven.Call.read("/v1/computer/", Map.of("computer", computer))).dataMap());
    }

    /**
     * Creates one Computer and answers its accepted operation. The change
     * carries the request's ID, or a new one, as its {@code Idempotency-Key},
     * so the SDK sends it again after a lost answer without making a second
     * Computer; {@link Accepted#requestId()} is that ID.
     */
    public Accepted create(CreateRequest request) {
        CreateRequest r = request.withRequestId();
        Response resp = heaven.call(Heaven.Call.change("/v1/computer/create", r.fields(), r.requestId()));
        return Accepted.fromJson(resp.dataMap());
    }

    /**
     * Creates one Computer and waits up to {@code timeout} for it to finish.
     * The answer says how it ended: {@link Created#ok()} once it runs,
     * {@link Created#done()} false if the deadline came first (it goes on).
     */
    public Created createAndWait(CreateRequest request, Duration timeout) {
        Accepted accepted = create(request);
        Operation op = heaven.operations().waitFor(accepted.operation().id(), timeout);
        if (!(op instanceof ComputerOperation cop)) {
            throw new IllegalStateException("A create's operation is one Computer's, not " + op);
        }
        return new Created(accepted, cop);
    }

    /**
     * Deletes Computers, by name or ID, with their disks and snapshots, at
     * once and without confirmation. A Computer refused is in
     * {@link DeleteResult#failed()}, not thrown. The change carries
     * {@code requestId}, or a new one when null.
     */
    public DeleteResult delete(Collection<String> computers, String requestId) {
        if (computers.isEmpty()) throw new IllegalArgumentException("Name at least one Computer to delete.");
        String id = requestId == null ? Heaven.newRequestId() : Heaven.checkedRequestId(requestId);
        Map<String, Object> body = Map.of("computers", List.copyOf(computers));
        return DeleteResult.fromJson(heaven.call(Heaven.Call.change("/v1/computer/delete", body, id)).dataMap());
    }

    /** {@link #delete(Collection, String)} with a new request ID. */
    public DeleteResult delete(String... computers) {
        return delete(List.of(computers), null);
    }
}
