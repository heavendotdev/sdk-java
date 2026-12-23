package dev.heaven.sdk;

import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The open standard input of one command. Each request says where its data
 * begins, and Heaven skips what the command already has, so a repeat gives
 * it nothing twice. One write goes at a time.
 */
final class Stdin {
    /** The least time between two requests while the command takes nothing. It doubles up to the most. */
    private static final long POLL = 250;
    private static final long MAX_POLL = 2000;
    /** How long Heaven may hold a request while the command reads, in seconds. */
    private static final int HOLD = 10;
    /** The largest offset that Heaven takes. */
    private static final long MAX_OFFSET = 1L << 62;
    private static final byte[] NOTHING = {};

    private final ReentrantLock turn = new ReentrantLock();
    /**
     * How much the command has, as an answer about open input said. The
     * answer about closed input can repeat the offset that it was asked with,
     * so it says nothing about what arrived.
     */
    private long has;
    private boolean known;
    /** Where the caller's next byte goes. It is behind {@link #has} while a caller sends its input again from the start. */
    private long at;
    /** Whether {@link #at} is where the caller is. Otherwise the caller has to say. */
    private boolean placed;
    private boolean closed;
    /** Whether the caller asked for the end. Input after that could still be cut off by it. */
    private boolean ending;
    /** What a write that failed sent from {@link #pendingAt} on. Any of it can still arrive. */
    private byte[] pending;
    private long pendingAt;

    /** {@code fresh} is for a command that was just started. Any other can have input, and the first request asks. */
    Stdin(boolean fresh) {
        this.known = fresh;
        this.placed = fresh;
    }

    /**
     * Give the command {@code data}, which begins at {@code position}, or where
     * the last write ended if that is null. Return how much the command has.
     */
    long write(SandboxJob job, Long position, byte[] data, Duration timeout) {
        if (position != null && (position < 0 || position > MAX_OFFSET)) {
            throw new IllegalArgumentException("The position is a number of bytes from 0 up. Nothing was sent.");
        }
        var wait = job.home().api().new Wait(timeout, () -> new SandboxTimeoutException(job.home().box(), job,
                "The command did not take all of the input in time. It keeps running. Write the same data again to go on. "
                        + "The command gets nothing twice."));
        take(job, wait);
        try {
            boolean ask = position == null ? data.length == 0 || !known : !known || position > has;
            if (ask && !closed) send(job, NOTHING, false, wait);
            // An empty write only says that the caller is there. It settles nothing.
            if (position == null && data.length == 0) return has;
            if (!closed && position == null && !placed) throw offset(job, " that you did not write through this job. Say with writeStdinAt() where this data begins. Nothing was written.");
            long from = position == null ? at : position;
            long end = from + data.length;
            if (!closed && from > has) {
                throw offset(job, ", so data from " + from + " on would leave a gap. Write what comes after them first. Nothing was written.");
            }
            if (!closed || end <= has) agree(job, from, data);
            if (!closed && ending && end > has) {
                throw refused(job, "stdin_closed", "You already closed the input, and that can still take effect and cut this data off. Nothing was sent.");
            }
            at = from;
            placed = true;
            long had = has;
            try {
                for (int idle = 0; has < end; ) {
                    if (closed) throw closed(job);
                    int start = (int) (has - from);
                    long before = has;
                    long asked = now(job);
                    send(job, Arrays.copyOfRange(data, start, Math.min(data.length, start + Contract.MAX_INPUT_BYTES)), false, wait);
                    if (!placed) throw conflict(job);
                    if (has > before) idle = 0;
                    else if (!closed) rest(job, wait, asked, idle++);
                }
            } catch (RuntimeException e) {
                if (data.length > 0 && (pending == null || end >= pendingAt + pending.length)) {
                    pending = data.clone();
                    pendingAt = from;
                }
                // Some of it arrived, and a repeat goes on after that, unless the command takes no more.
                if (has > had && !closed && placed && e instanceof HeavenException partly) partly.sent(null, true);
                throw e;
            }
            at = end;
            if (pending != null && end >= pendingAt + pending.length) pending = null;
            return has;
        } finally {
            turn.unlock();
        }
    }

    /** Ask how much the command has. This also tells Heaven that the caller is still there. */
    SandboxStdin status(SandboxJob job) {
        var wait = job.home().api().new Wait(null, null);
        take(job, wait);
        try {
            if (!closed) send(job, NOTHING, false, wait);
            return new SandboxStdin(has, closed);
        } finally {
            turn.unlock();
        }
    }

    /** End the input, unless some of it is missing or it is not known whether any is. */
    void close(SandboxJob job, Duration timeout) {
        var wait = job.home().api().new Wait(timeout, () -> new SandboxTimeoutException(job.home().box(), job,
                "Heaven did not confirm in time that the input is closed. The command keeps running. Close the input again to go on."));
        take(job, wait);
        try {
            if (!known && !closed) send(job, NOTHING, false, wait);
            if (pending != null) {
                if (closed) throw closed(job);
                throw refused(job, "stdin_conflict", "The last write failed, so some of the input can be missing. Write the same data again and "
                        + "then close the input, or cancel the command. The input was not closed.");
            }
            if (closed) return;
            if (!placed) {
                throw offset(job, " that you did not write through this job. Write it again from the start or go on after it with writeStdinAt() before you close it. The input was not closed.");
            }
            if (at < has) {
                throw offset(job, ", and you wrote it again up to " + at + ". Write the rest of it before you close it. The input was not closed.");
            }
            ending = true;
            boolean sent = false;
            try {
                for (int idle = 0; !closed; idle++) {
                    long asked = now(job);
                    send(job, NOTHING, true, wait);
                    sent = true;
                    if (!placed) throw conflict(job);
                    if (!closed) rest(job, wait, asked, idle);
                }
            } catch (HeavenException e) {
                if (sent && placed) e.sent(null, true); // The end can still take effect.
                throw e;
            }
        } finally {
            turn.unlock();
        }
    }

    private void take(SandboxJob job, Sandboxes.Wait wait) {
        try {
            var left = wait.left();
            if (left == null) turn.lockInterruptibly();
            else if (!turn.tryLock(left.toNanos(), TimeUnit.NANOSECONDS)) throw wait.late.get();
        } catch (InterruptedException e) {
            throw about(Heaven.interrupted(null), job);
        }
    }

    /** Refuse data that differs from a failed write where both have bytes: either of them could arrive there. */
    private void agree(SandboxJob job, long from, byte[] data) {
        if (pending == null) return;
        long start = Math.max(from, pendingAt);
        long end = Math.min(from + data.length, pendingAt + pending.length);
        if (start < end && Arrays.mismatch(data, (int) (start - from), (int) (end - from),
                pending, (int) (start - pendingAt), (int) (end - pendingAt)) >= 0) {
            throw refused(job, "stdin_conflict", "The last write failed, and some of it may have arrived. Write the same data again before "
                    + "anything else, or cancel the command. Nothing was sent.");
        }
    }

    /** Send one part from {@link #has} on, and note how much the command has then. */
    private void send(SandboxJob job, byte[] part, boolean end, Sandboxes.Wait wait) {
        var call = new Heaven.Call(Contract.inputRequest(job.sandboxId(), job.id(), Fields.of("offset", has, "data", part, "end", end)));
        call.key = null; // The offset makes a repeat safe.
        call.changes = part.length > 0 || end;
        call.repeat = "Some of the input may have arrived. Make the same call again to go on. The command gets nothing twice.";
        call.hold = HOLD;
        call.wait = wait;
        call.reconnect = Heaven.RECONNECT;
        try {
            var taken = Fields.wholeOrNull(job.home().api().client.send(call), Contract.InputResult::from,
                    r -> r.closed() != null && r.offset() != null && r.offset() >= 0);
            if (taken == null) throw call.lacks("how much input the command took");
            if (taken.closed()) {
                closed = true;
                return;
            }
            if (known) {
                if (taken.offset() < has) throw conflict(job);
                long most = has + part.length;
                if (pending != null) most = Math.max(most, pendingAt + pending.length);
                if (taken.offset() > most) placed = false; // Someone else wrote.
            } else {
                known = true;
                placed = taken.offset() == 0;
            }
            has = taken.offset();
        } catch (HeavenException e) {
            throw about(e, job);
        }
    }

    private static long now(SandboxJob job) {
        return job.home().api().client.clock.nanos();
    }

    /** Heaven mostly holds a request while the command is slow to read. Wait here when it did not. */
    private static void rest(SandboxJob job, Sandboxes.Wait wait, long asked, int idle) {
        try {
            wait.pause(Duration.ofMillis(Math.min(POLL << Math.min(idle, 3), MAX_POLL)).minusNanos(now(job) - asked));
        } catch (HeavenException e) {
            throw about(e, job);
        }
    }

    private static HeavenException about(HeavenException e, SandboxJob job) {
        e.about(null, job.id());
        return e;
    }

    private static HeavenException refused(SandboxJob job, String code, String message) {
        return about(new HeavenException(code, message, null, Map.of(), null), job);
    }

    private static HeavenException closed(SandboxJob job) {
        return refused(job, "stdin_closed", "The command takes no more input, and it may not have all that you wrote. "
                + "Its input was closed, it ended, or it was started without stdinOpen.");
    }

    private static HeavenException conflict(SandboxJob job) {
        return refused(job, "stdin_conflict", "The command has other input than you wrote, so something else writes to it too. "
                + "Write its input from one place only. stdinStatus() says how much it has.");
    }

    /** The caller has to say where its input is. {@code why} goes on after how much the command has. */
    private HeavenException offset(SandboxJob job, String why) {
        return refused(job, "stdin_offset", "The command has " + has + " bytes of input" + why);
    }
}
