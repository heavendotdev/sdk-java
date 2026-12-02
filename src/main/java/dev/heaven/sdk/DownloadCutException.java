package dev.heaven.sdk;

/**
 * A download cut short after {@link #bytes()} arrived, of kind
 * {@code unavailable}: reading changes nothing in the Computer, so it can be
 * sent again. {@link ComputerFiles#download(String, String, java.io.OutputStream)}
 * has written those bytes, for the caller to discard;
 * {@link ComputerFiles#download(String, String, java.nio.file.Path)} left the
 * local file as it was.
 */
public final class DownloadCutException extends HeavenException {
    private static final long serialVersionUID = 1L;
    private final long bytes;

    DownloadCutException(String message, long bytes, int status, String heavenRequestId, Throwable cause) {
        super(ApiError.of(UNAVAILABLE, message, null, null), status, heavenRequestId, false);
        this.bytes = bytes;
        if (cause != null) initCause(cause);
    }

    /** How many bytes arrived before the download was cut short. */
    public long bytes() {
        return bytes;
    }
}
