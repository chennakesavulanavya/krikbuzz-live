package live.krikbuzz.ws;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * WebSocket settings (krikbuzz.ws.*).
 *
 * @param maxInboundBytes         largest client-to-server text frame accepted; larger frames close with 1009
 * @param simulatedMatchIds       matches reported as simulated in the hello message (config-driven until the simulator lands)
 * @param pollIntervalMs          how often each match dispatcher reads committed balls from the database
 * @param pageSize                balls per database read (dispatcher and replay)
 * @param outboundQueueCapacity   per-subscriber bounded outbound queue; overflow closes only that subscriber (1013)
 * @param handoffBufferCapacity   per-subscriber bounded buffer of live balls held while replay is in progress
 * @param sendStallTimeoutMs      longest a replay waits for a full outbound queue to drain, and the blocking-send timeout
 * @param terminalGraceMs         longest the closer waits for a failed subscriber's writer to finish (and send its terminal
 *                                error frame) before closing the session. 0 disables terminal frames and restores the
 *                                pre-C2 behaviour exactly. Otherwise it must be smaller than sendStallTimeoutMs.
 */
@ConfigurationProperties("krikbuzz.ws")
public record WsProperties(Integer maxInboundBytes, List<String> simulatedMatchIds, Integer pollIntervalMs,
        Integer pageSize, Integer outboundQueueCapacity, Integer handoffBufferCapacity, Integer sendStallTimeoutMs,
        Integer terminalGraceMs) {
    /** Compatibility: the seven-setting form used before Phase C2 (terminal grace takes its default). */
    public WsProperties(Integer maxInboundBytes, List<String> simulatedMatchIds, Integer pollIntervalMs, Integer pageSize,
            Integer outboundQueueCapacity, Integer handoffBufferCapacity, Integer sendStallTimeoutMs) {
        this(maxInboundBytes, simulatedMatchIds, pollIntervalMs, pageSize, outboundQueueCapacity, handoffBufferCapacity,
                sendStallTimeoutMs, null);
    }

    @ConstructorBinding
    public WsProperties {
        if (maxInboundBytes == null) maxInboundBytes = 1024;
        if (pollIntervalMs == null) pollIntervalMs = 200;
        if (pageSize == null) pageSize = 500;
        if (outboundQueueCapacity == null) outboundQueueCapacity = 1000;
        if (handoffBufferCapacity == null) handoffBufferCapacity = 1000;
        if (sendStallTimeoutMs == null) sendStallTimeoutMs = 5000;
        for (int v : new int[] {maxInboundBytes, pollIntervalMs, pageSize, outboundQueueCapacity, handoffBufferCapacity, sendStallTimeoutMs}) {
            if (v < 1) throw new IllegalStateException("krikbuzz.ws.* numeric settings must be positive");
        }
        if (terminalGraceMs == null) terminalGraceMs = 1000;
        if (terminalGraceMs < 0) {
            throw new IllegalStateException("krikbuzz.ws.terminal-grace-ms must be >= 0 (0 disables terminal frames), was " + terminalGraceMs);
        }
        if (terminalGraceMs > 0 && terminalGraceMs >= sendStallTimeoutMs) {
            throw new IllegalStateException("krikbuzz.ws.terminal-grace-ms (" + terminalGraceMs
                    + ") must be smaller than krikbuzz.ws.send-stall-timeout-ms (" + sendStallTimeoutMs + ")");
        }
        simulatedMatchIds = simulatedMatchIds == null ? List.of() : List.copyOf(simulatedMatchIds);
    }

    /** Test/factory convenience: defaults everywhere. */
    public static WsProperties defaults() {
        return new WsProperties(null, null, null, null, null, null, null, null);
    }
}
