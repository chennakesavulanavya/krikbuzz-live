package live.krikbuzz.ws;

import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/** Registers the public, read-only match feed at /ws. Origins come from krikbuzz.cors.allowed-origins. */
@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {
    private final MatchSocketHandler handler;
    private final MatchHandshakeInterceptor interceptor;
    private final String[] allowedOrigins;

    public WebSocketConfig(MatchSocketHandler handler, MatchHandshakeInterceptor interceptor,
            @Value("${krikbuzz.cors.allowed-origins}") List<String> allowedOrigins) {
        this.handler = handler;
        this.interceptor = interceptor;
        this.allowedOrigins = allowedOrigins.toArray(String[]::new);
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        // The interceptor performs the authoritative origin check (first, so errors leak nothing);
        // Spring's own check is configured identically so the two never disagree.
        registry.addHandler(handler, "/ws")
                .addInterceptors(interceptor)
                .setAllowedOriginPatterns(allowedOrigins);
    }
}
