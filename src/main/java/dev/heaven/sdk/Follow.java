package dev.heaven.sdk;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Reads a command's output after one point, until it has ended and nothing
 * is left. A lost answer is asked for again from the same place, so nothing
 * is missed or read twice.
 */
final class Follow {
    /** The least time between two reads of output that is still being written. */
    private static final Duration OUTPUT = Duration.ofMillis(100);
    private static final Duration POLL = Duration.ofMillis(250);
    /** A read with more than this much output is followed at once. */
    private static final int BIG = 64 * 1024;

    private final SandboxJob job;
    private final Sandboxes.Wait wait;
    private final Utf8 out = new Utf8();
    private final Utf8 err = new Utf8();
    private String after;
    /** What has been read, or null when the reading began after the start. */
    private Long seen;
    private long last;
    private Duration gap = Duration.ZERO;
    /** Whether the caller was told that Heaven has less output than was read before. */
    private boolean behind;
    /** True once the command has ended and all of its output was read. */
    boolean done;
    /** Whether the last answer has something to show: output, or the word that some of it is missing. */
    boolean news;

    Follow(SandboxJob job, String after, Sandboxes.Wait wait) {
        this.job = job;
        this.after = after == null || after.isEmpty() ? null : after;
        this.wait = wait;
        // What is left to read is only known for a read from the start.
        this.seen = this.after == null ? 0L : null;
        wait.late = () -> new SandboxTimeoutException(job.home().box(), job);
    }

    /**
     * The next answer, with only what is new. The cursor never goes back, so
     * no output comes twice and a saved {@code next()} is always good.
     */
    SandboxJob read() {
        wait.left();
        last = job.home().api().client.clock.nanos();
        Map<String, Object> answer;
        try {
            answer = new LinkedHashMap<>(wait.send(fields -> {
                fields.put("after", after);
                return Contract.logsRequest(job.sandboxId(), job.id(), fields);
            }));
        } catch (HeavenException e) {
            e.about(null, job.id());
            throw e;
        }
        var read = job.now(answer);
        int size = read.size();
        boolean ended = !read.waiting();
        Long printed = read.printed();
        // A cursor counts the bytes of both streams. One that is no number can only be compared as it is.
        long from = after == null ? 0 : count(after);
        long to = count(read.next());
        boolean counts = from >= 0 && to >= 0;
        boolean moved = counts ? to > from : read.next() != null && !read.next().equals(after);
        if (size > 0 && !moved) {
            var e = new HeavenException("no_answer", "Heaven answered with output but without a place to go on from, so it could come twice. "
                    + "Follow the command again from the last next().", null, Map.of(), null);
            e.about(null, job.id());
            throw e;
        }
        boolean lost = read.truncated();
        boolean tell = lost && (moved || ended);
        boolean all = seen != null && printed != null && seen + size == printed;
        if (counts) {
            all = printed != null && Math.max(from, to) >= printed;
            // Heaven left bytes out, or it ended and has no more although it says that there is.
            boolean hole = to > from + size || ended && !moved && printed != null && !all;
            // It has less than was read before, as after a crash. What it prints up to there would be skipped.
            boolean less = to < from && !behind;
            if (less) behind = true;
            if (hole || less) lost = tell = true;
        }
        done = ended && (all || size == 0 && (!moved || printed == null));
        if (moved || after == null && read.next() != null) after = read.next();
        if (seen != null) seen += size;
        if (after != null) answer.put("next", after);
        answer.put("truncated", lost);
        var chunk = job.now(answer).decoded(out, err, done);
        news = size > 0 || !chunk.stdout().isEmpty() || !chunk.stderr().isEmpty() || tell;
        // Output often comes in many small pieces. An answer without any was not held.
        gap = ended || size > BIG ? Duration.ZERO : size > 0 ? OUTPUT : POLL;
        return chunk;
    }

    /** The number of bytes that a cursor stands for, or -1. */
    private static long count(String cursor) {
        return cursor != null && cursor.matches("[0-9]{1,18}") ? Long.parseLong(cursor) : -1;
    }

    /** Wait before the next read, if that one would come too soon. */
    void pause() {
        long since = job.home().api().client.clock.nanos() - last;
        wait.pause(gap.minusNanos(since));
    }

    /**
     * Read all output to the end of the command, and pass the text on as it
     * comes. The result is the last answer with all of the output.
     */
    SandboxJob collect(Consumer<String> onStdout, Consumer<String> onStderr) {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        boolean truncated = false;
        while (true) {
            var chunk = read();
            stdout.writeBytes(chunk.stdoutRaw());
            stderr.writeBytes(chunk.stderrRaw());
            truncated |= chunk.truncated();
            if (onStdout != null && !chunk.stdout().isEmpty()) onStdout.accept(chunk.stdout());
            if (onStderr != null && !chunk.stderr().isEmpty()) onStderr.accept(chunk.stderr());
            if (done) return chunk.joined(stdout.toByteArray(), stderr.toByteArray(), truncated);
            pause();
        }
    }
}
