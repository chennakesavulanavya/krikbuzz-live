package live.krikbuzz.ws;

/** Where a subscriber's writer thread sends encoded messages. write() may block; close() is called off any lock. */
interface OutboundSink {
    void write(String json) throws Exception;

    void close(int code, String reason);
}
