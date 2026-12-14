package dev.heaven.sdk;

/**
 * A refusal from Heaven, or a request whose outcome the client could not
 * learn.
 *
 * <p>{@link #error()} holds the refusal as the lobby sent it. Branch on
 * {@link #kind()} (the constants below); show {@link #getMessage()}.
 *
 * <p>Two kinds also come from the client when no answer could be read:
 * {@link #UNKNOWN} for a change that may have been done (send it again with
 * the same {@link #requestId()}, or check first when it has none), and
 * {@link #UNAVAILABLE} for a read or for a request that never reached
 * Heaven. Those have {@link #status()} 0. {@link #REDIRECT} is a 3xx answer,
 * which is never followed.
 */
public class HeavenException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** 400: a wrong field, value, size or syntax. */
    public static final String INVALID = "invalid";
    /** 401: no credential, or one expired or revoked. */
    public static final String UNAUTHENTICATED = "unauthenticated";
    /** 402: payment first; {@link #url()} is the page that pays it. */
    public static final String PAYMENT_REQUIRED = "payment_required";
    /** 403: the credential may not do this. */
    public static final String DENIED = "denied";
    /** 404: nothing by that name that you may reach. */
    public static final String NOT_FOUND = "not_found";
    /** 409: the state refuses it, or a request ID was reused for a different request. */
    public static final String CONFLICT = "conflict";
    /** 409: the pool, its storage or its host is full. */
    public static final String OVER_CAPACITY = "over_capacity";
    /** 429: not accepted, nothing changed; send it again shortly. */
    public static final String BUSY = "busy";
    /** 429: not accepted; send it again after {@link #retryAfter()}. */
    public static final String RATE_LIMITED = "rate_limited";
    /** 503: refused before anything changed, for a reason that passes. */
    public static final String UNAVAILABLE = "unavailable";
    /** 503, or no answer: the outcome is not established, which never means failed. */
    public static final String UNKNOWN = "unknown";
    /** A 3xx answer from the origin, not followed. Only the client makes it. */
    public static final String REDIRECT = "redirect";

    private final transient ApiError error;
    private String pollId;
    private final int status;
    private final String heavenRequestId;
    // Whether the lobby itself sent this error object, as opposed to the
    // client making it for an answer lost, cut short or not Heaven's.
    private final boolean fromHeaven;

    public HeavenException(ApiError error, int status, String heavenRequestId) {
        this(error, status, heavenRequestId, true);
    }

    HeavenException(ApiError error, int status, String heavenRequestId, boolean fromHeaven) {
        super(error.message());
        this.error = error;
        this.status = status;
        this.heavenRequestId = heavenRequestId;
        this.fromHeaven = fromHeaven;
    }

    /**
     * Whether Heaven's lobby sent this refusal as its JSON error. False when
     * the client made it: no answer, an answer cut short or garbled, a
     * proxy's page, or a redirect.
     */
    public boolean fromHeaven() {
        return fromHeaven;
    }

    /** The refusal as the lobby sent it, or as the client made it. */
    public ApiError error() {
        return error;
    }

    public String kind() {
        return error.kind();
    }

    /** Whether this is the given kind, such as {@link #NOT_FOUND}. */
    public boolean is(String kind) {
        return error.kind().equals(kind);
    }

    /**
     * Whether the change may or may not have been done: Heaven's
     * {@code unknown}, or a change whose answer was lost. Send the same
     * change again with {@link #requestId()} when it has one; otherwise
     * read what it changes first.
     */
    public boolean isUnknownOutcome() {
        return is(UNKNOWN);
    }

    /** The HTTP status, or 0 when no answer arrived. */
    public int status() {
        return status;
    }

    /** The change's request ID, or null. */
    public String requestId() {
        return error.requestId();
    }

    /** The operation to read before repeating the work, or null. */
    public String operationId() {
        return error.operationId() != null ? error.operationId() : pollId;
    }

    void polling(String id) {
        this.pollId = id;
    }

    /** The page that fixes it, such as Stripe's for {@code payment_required}, or null. */
    public String url() {
        return error.url();
    }

    /** The command the message suggests, or null. */
    public ApiError.ErrorAction action() {
        return error.action();
    }

    /** Seconds to wait before sending it again, or null. */
    public Integer retryAfter() {
        return error.retryAfter();
    }

    /**
     * The {@code Heaven-Request-Id} header, to quote to support. It is a
     * request ID to retry with only when the command takes one.
     */
    public String heavenRequestId() {
        return heavenRequestId;
    }

    @Override
    public String toString() {
        return "HeavenException{kind=" + kind() + ", status=" + status + ", message=" + getMessage() + "}";
    }
}
