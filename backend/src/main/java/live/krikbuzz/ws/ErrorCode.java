package live.krikbuzz.ws;

/**
 * Public protocol codes of the terminal error frame sent on an established connection (Phase C2). These are
 * deliberately separate from {@link FailureReason}, the internal cause: several causes can share one public code, and
 * a public message never carries exception text. {@code since_ahead} (Phase C1) is sent before any subscriber exists and
 * has its own encoder, so it is not part of this enum.
 *
 * <p>{@code retry} means: reconnecting with the same cursor, with backoff, is appropriate.
 */
enum ErrorCode {
    SLOW_CONSUMER("slow_consumer", "client is not keeping up with the feed", true, 1013),
    FEED_ERROR("feed_error", "the live feed is temporarily unavailable", true, 1011),
    SERVER_SHUTDOWN("server_shutdown", "server is shutting down", true, 1001),
    INTERNAL_ERROR("internal_error", "internal server error", true, 1011);

    final String code;
    final String message;
    final boolean retry;
    final int closeCode;

    ErrorCode(String code, String message, boolean retry, int closeCode) {
        this.code = code;
        this.message = message;
        this.retry = retry;
        this.closeCode = closeCode;
    }
}
