package dev.heaven.sdk;

/**
 * A streamed command that began but whose exit status never arrived: the
 * lobby ended its stream with an error line ({@link #fromHeaven()} true,
 * the message is the lobby's), or the stream was cut short, garbled, timed
 * out or closed early ({@link #fromHeaven()} false). Its kind is always
 * {@link #UNKNOWN}: the command may have run, wholly or in part, and it is
 * never run again for you. Check inside the Computer before running it
 * again.
 *
 * <p>A refusal before the stream began is an ordinary
 * {@link HeavenException}, not this.
 */
public final class ExecStreamException extends HeavenException {
    private static final long serialVersionUID = 1L;

    ExecStreamException(String message, int status, String heavenRequestId, boolean fromHeaven) {
        super(ApiError.of(UNKNOWN, message, null, null), status, heavenRequestId, fromHeaven);
    }
}
