package live.krikbuzz.match.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Minimal real WebSocket client that stamps every message with System.nanoTime() on arrival. */
final class SimWsClient implements WebSocket.Listener {
    record Msg(long nanos, String text) {}

    private static final ObjectMapper OM = new ObjectMapper();
    final List<Msg> msgs = new CopyOnWriteArrayList<>();
    final CompletableFuture<Integer> closed = new CompletableFuture<>();
    private final StringBuilder partial = new StringBuilder();
    private WebSocket socket;

    static SimWsClient connect(int port, String matchId, long since) throws Exception {
        SimWsClient c = new SimWsClient();
        c.socket = HttpClient.newHttpClient().newWebSocketBuilder()
                .buildAsync(URI.create("ws://localhost:" + port + "/ws?matchId=" + matchId + "&since=" + since), c)
                .get(10, TimeUnit.SECONDS);
        return c;
    }

    @Override public void onOpen(WebSocket ws) { ws.request(1); }

    @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
        long t = System.nanoTime();
        partial.append(data);
        if (last) { msgs.add(new Msg(t, partial.toString())); partial.setLength(0); }
        ws.request(1);
        return null;
    }

    @Override public CompletionStage<?> onClose(WebSocket ws, int code, String reason) { closed.complete(code); return null; }
    @Override public void onError(WebSocket ws, Throwable error) { closed.complete(-1); }

    static JsonNode json(String text) {
        try { return OM.readTree(text); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** All received frames of the given type, in arrival order. */
    List<Msg> ofType(String type) {
        List<Msg> out = new ArrayList<>();
        for (Msg m : msgs) if (type.equals(json(m.text()).path("type").asText())) out.add(m);
        return out;
    }

    static boolean await(BooleanSupplier cond, long timeoutMs) throws InterruptedException {
        long end = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < end) {
            if (cond.getAsBoolean()) return true;
            Thread.sleep(10);
        }
        return cond.getAsBoolean();
    }

    boolean awaitType(String type, int count, long timeoutMs) throws InterruptedException {
        return await(() -> ofType(type).size() >= count, timeoutMs);
    }

    void close() { if (!socket.isOutputClosed()) socket.sendClose(WebSocket.NORMAL_CLOSURE, "bye"); }
}
