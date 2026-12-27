package live.krikbuzz.ws;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.*;

/** Minimal WebSocket test client on the JDK's built-in java.net.http (no extra dependency). */
final class WsTestClient implements WebSocket.Listener {
    final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
    final CompletableFuture<Integer> closeCode = new CompletableFuture<>();
    final CompletableFuture<String> closeReason = new CompletableFuture<>();
    private final StringBuilder partial = new StringBuilder();
    private WebSocket socket;

    /** Connects; a rejected handshake surfaces as HandshakeRejected carrying the HTTP status. */
    static WsTestClient connect(URI uri, Map<String, String> headers) throws Exception {
        WsTestClient c = new WsTestClient();
        var b = HttpClient.newHttpClient().newWebSocketBuilder();
        headers.forEach(b::header);
        try {
            c.socket = b.buildAsync(uri, c).get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof WebSocketHandshakeException h) {
                throw new HandshakeRejected(h.getResponse().statusCode());
            }
            throw e;
        }
        return c;
    }

    static final class HandshakeRejected extends Exception {
        final int status;
        HandshakeRejected(int status) { super("handshake rejected with HTTP " + status); this.status = status; }
    }

    String next(long timeoutMs) throws InterruptedException { return messages.poll(timeoutMs, TimeUnit.MILLISECONDS); }

    void sendText(String s) throws Exception { socket.sendText(s, true).get(5, TimeUnit.SECONDS); }
    void sendBinary(byte[] b) throws Exception { socket.sendBinary(ByteBuffer.wrap(b), true).get(5, TimeUnit.SECONDS); }
    boolean isOpen() { return !socket.isInputClosed() && !socket.isOutputClosed(); }
    void close() { if (!socket.isOutputClosed()) socket.sendClose(WebSocket.NORMAL_CLOSURE, "bye"); }

    @Override public void onOpen(WebSocket ws) { ws.request(1); }
    @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
        partial.append(data);
        if (last) { messages.add(partial.toString()); partial.setLength(0); }
        ws.request(1);
        return null;
    }
    @Override public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
        closeReason.complete(reason);
        closeCode.complete(code);
        return null;
    }
    @Override public void onError(WebSocket ws, Throwable error) { closeCode.complete(-1); }
}
