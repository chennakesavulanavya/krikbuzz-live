package live.krikbuzz.ws;

/**
 * Why a subscriber ended (the internal cause). closeCode 0 means no close frame is sent (the client already left).
 * errorCode is the public code of the terminal frame, or null when no frame is ever sent: a broken socket
 * (SEND_ERROR) and a client that left (CLIENT_CLOSED) cannot be told anything.
 */
enum FailureReason {
    SLOW_CONSUMER(1013, "slow_consumer", ErrorCode.SLOW_CONSUMER),
    BUFFER_OVERFLOW(1013, "overflow", ErrorCode.SLOW_CONSUMER),
    SEND_ERROR(1011, "internal", null),
    FEED_ERROR(1011, "internal", ErrorCode.FEED_ERROR),
    SHUTDOWN(1001, "server_shutdown", ErrorCode.SERVER_SHUTDOWN),
    /** An internal fault on a healthy socket (e.g. an exception while offering a ball, or a stray writer interrupt). */
    INTERNAL(1011, "internal", ErrorCode.INTERNAL_ERROR),
    /** The subscriber could not be started (e.g. a thread could not be created). */
    START_FAILED(1011, "internal", ErrorCode.INTERNAL_ERROR),
    CLIENT_CLOSED(0, "", null);

    final int closeCode;
    final String closeText;
    final ErrorCode errorCode;

    FailureReason(int closeCode, String closeText, ErrorCode errorCode) {
        this.closeCode = closeCode;
        this.closeText = closeText;
        this.errorCode = errorCode;
    }
}
