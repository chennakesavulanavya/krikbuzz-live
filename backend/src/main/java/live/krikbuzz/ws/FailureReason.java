package live.krikbuzz.ws;

/** Why a subscriber ended. closeCode 0 means no close frame is sent (the client already left). */
enum FailureReason {
    SLOW_CONSUMER(1013, "slow_consumer"),
    BUFFER_OVERFLOW(1013, "overflow"),
    SEND_ERROR(1011, "internal"),
    FEED_ERROR(1011, "internal"),
    SHUTDOWN(1001, "server_shutdown"),
    CLIENT_CLOSED(0, "");

    final int closeCode;
    final String closeText;

    FailureReason(int closeCode, String closeText) {
        this.closeCode = closeCode;
        this.closeText = closeText;
    }
}
