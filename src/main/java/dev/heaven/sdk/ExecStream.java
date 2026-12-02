package dev.heaven.sdk;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A command running in a Computer, its output arriving as it is written:
 * {@link Heaven#execStream}. Iterate it for the output, a {@link Chunk} of
 * standard output or standard error at a time, then read
 * {@link #exitCode()}; or let {@link #copyTo} do both.
 *
 * <pre>{@code
 * try (ExecStream run = heaven.execStream("blog", "make test")) {
 *     for (ExecStream.Chunk c : run) {
 *         (c.stderr() ? System.err : System.out).write(c.data());
 *     }
 *     System.out.println("exit " + run.exitCode());
 * }
 * }</pre>
 *
 * <p>A non-zero exit is the answer, not an exception. When the stream ends
 * without an exit status (the lobby's error line, a connection cut, a line
 * that cannot be read, the stream timeout, or {@link #close()} first),
 * iterating throws {@link ExecStreamException}: whether the command
 * finished is unknown, and it is never run again for you.
 *
 * <p>Closing it before the exit status ends the request, and the command
 * with it. Use it in try-with-resources. It is read by one thread.
 */
public final class ExecStream implements Iterable<ExecStream.Chunk>, AutoCloseable {
    /** The longest line read; the lobby's are at most about 44 KiB. */
    static final int MAX_LINE = 16 << 20;

    /**
     * One piece of output, as the Computer wrote it.
     *
     * @param stderr whether it is standard error; otherwise standard output
     * @param data the bytes, as written: not necessarily whole lines or characters
     */
    public record Chunk(boolean stderr, byte[] data) {
        public Chunk {
            data = data.clone();
        }

        @Override
        public byte[] data() {
            return data.clone();
        }

        /** The bytes as UTF-8, undecodable ones replaced. A character can straddle two chunks. */
        public String text() {
            try {
                return StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPLACE)
                        .onUnmappableCharacter(CodingErrorAction.REPLACE)
                        .decode(ByteBuffer.wrap(data))
                        .toString();
            } catch (java.nio.charset.CharacterCodingException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public String toString() {
            return "Chunk{" + (stderr ? "stderr" : "stdout") + ", " + data.length + " bytes}";
        }
    }

    private final InputStream body;
    private final String heavenRequestId;
    private final Duration timeout;
    private final CompletableFuture<Void> deadline = new CompletableFuture<>();
    private volatile boolean timedOut;
    private volatile boolean closed;
    private boolean iterated;
    private Integer exitCode;
    private ExecStreamException failure;
    private Chunk ahead;

    ExecStream(InputStream body, String heavenRequestId, Duration timeout, long deadlineNanos) {
        this.body = body;
        this.heavenRequestId = heavenRequestId;
        this.timeout = timeout;
        long left = Math.max(1, deadlineNanos - System.nanoTime());
        // At the stream's deadline its body is closed, which ends a read
        // waiting for a quiet command. Ending the stream first cancels it.
        deadline.orTimeout(left, TimeUnit.NANOSECONDS).whenComplete((v, e) -> {
            if (e instanceof TimeoutException) {
                timedOut = true;
                closeBody();
            }
        });
    }

    /** The {@code Heaven-Request-Id} of the request, to quote to support. */
    public String heavenRequestId() {
        return heavenRequestId;
    }

    /**
     * The output as it arrives. One iteration per stream: it reads the
     * stream, and ends at the exit status. {@code hasNext()} throws
     * {@link ExecStreamException} if the stream ends without one.
     */
    @Override
    public Iterator<Chunk> iterator() {
        if (iterated) throw new IllegalStateException("An ExecStream is read once.");
        iterated = true;
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                if (ahead == null && exitCode == null) ahead = read();
                return ahead != null;
            }

            @Override
            public Chunk next() {
                if (!hasNext()) throw new NoSuchElementException();
                Chunk c = ahead;
                ahead = null;
                return c;
            }
        };
    }

    /**
     * The command's exit status, once the output has been read to the end.
     * Throws {@link ExecStreamException} if the stream ended without one.
     */
    public int exitCode() {
        if (failure != null) throw failure;
        if (exitCode != null) return exitCode;
        if (closed) throw fail(lost(""), false);
        throw new IllegalStateException("Read the output to its end first (iterate it, or copyTo).");
    }

    /**
     * Writes the output to {@code stdout} and {@code stderr} as it arrives,
     * flushing each chunk, and answers the exit status. Throws
     * {@link ExecStreamException} if the stream ends without one, and
     * {@link UncheckedIOException} if writing fails, after closing the
     * stream (which ends the command).
     */
    public int copyTo(OutputStream stdout, OutputStream stderr) {
        for (Chunk c : this) {
            OutputStream out = c.stderr() ? stderr : stdout;
            try {
                out.write(c.data);
                out.flush();
            } catch (IOException e) {
                close();
                throw new UncheckedIOException(e);
            }
        }
        return exitCode();
    }

    /**
     * Ends the request. Before the exit status arrives, that ends the
     * command too, and its outcome is unknown. Another thread may call it
     * to stop a read that is waiting.
     */
    @Override
    public void close() {
        closed = true;
        closeBody();
    }

    private void closeBody() {
        deadline.complete(null);
        try {
            body.close();
        } catch (IOException ignored) {
            // Closing is all that is wanted.
        }
    }

    /** The next chunk, or null at the exit status. */
    private Chunk read() {
        if (failure != null) throw failure;
        if (closed) throw fail(lost(""), false);
        while (true) {
            byte[] line;
            try {
                line = line();
            } catch (IOException e) {
                throw fail(lost(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), false);
            }
            if (line == null) throw fail(lost("The stream ended without the command's exit status."), false);
            if (line.length == 0) continue;
            Map<String, Object> m;
            try {
                m = Fields.map(Json.parse(new String(line, StandardCharsets.UTF_8)));
            } catch (RuntimeException e) {
                throw fail(lost("A line of the stream could not be read."), false);
            }
            for (String stream : new String[] {"stdout", "stderr"}) {
                if (!m.containsKey(stream)) continue;
                if (!(m.get(stream) instanceof String b64)) throw fail(lost("A line of the stream could not be read."), false);
                try {
                    return new Chunk(stream.equals("stderr"), Base64.getDecoder().decode(b64));
                } catch (IllegalArgumentException e) {
                    throw fail(lost("A line of the stream could not be read."), false);
                }
            }
            if (m.get("exit_code") instanceof Number code) {
                exitCode = code.intValue();
                closeBody();
                return null;
            }
            if (m.get("error") instanceof String message) {
                throw fail(message, true);
            }
            // A line this SDK does not know yet: skipped.
        }
    }

    private String lost(String reason) {
        if (timedOut) {
            return "No exit status within the stream timeout (" + timeout + "), so the stream was closed and whether the command finished is unknown. Check the Computer before running it again.";
        }
        if (closed) {
            return "The stream was closed before the command's exit status arrived, so whether it finished is unknown. Check the Computer before running it again.";
        }
        return reason + " Whether the command finished is unknown: check the Computer before running it again.";
    }

    private ExecStreamException fail(String message, boolean fromHeaven) {
        failure = new ExecStreamException(message, 200, heavenRequestId, fromHeaven);
        closeBody();
        return failure;
    }

    /** One line without its newline, or null at the end of the stream. */
    private byte[] line() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        while (true) {
            int b = body.read();
            if (b < 0) return buf.size() == 0 ? null : malformedEnd();
            if (b == '\n') return buf.toByteArray();
            if (buf.size() >= MAX_LINE) throw new IOException("A line of the stream was longer than " + MAX_LINE + " bytes.");
            buf.write(b);
        }
    }

    private static byte[] malformedEnd() throws IOException {
        throw new IOException("The stream ended in the middle of a line.");
    }

    @Override
    public String toString() {
        return "ExecStream{" + (exitCode != null ? "exitCode=" + exitCode : failure != null ? "failed" : "running") + "}";
    }
}
