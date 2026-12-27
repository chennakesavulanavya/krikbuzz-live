package live.krikbuzz.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import live.krikbuzz.match.BallService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.util.MultiValueMap;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.WebUtils;

/**
 * Validates /ws?matchId=&since= BEFORE the protocol upgrade. Failures are plain HTTP responses with a JSON body
 * {"error": "..."}: 403 origin, 400 bad parameters, 404 unknown match, 503 database unavailable.
 * The origin is checked first so a disallowed origin learns nothing about which matches exist.
 */
@Component
public class MatchHandshakeInterceptor implements HandshakeInterceptor {
    static final String ATTR_MATCH_ID = "matchId";
    static final String ATTR_SINCE = "since";
    static final String ATTR_SERVER_LAST_SEQ = "serverLastSeq";

    private static final Pattern MATCH_ID = Pattern.compile("[A-Za-z0-9_-]{1,40}");
    private static final Pattern SINCE = Pattern.compile("[0-9]{1,18}");   // non-negative, cannot overflow long

    private final BallService ballService;
    private final ObjectMapper json;
    private final CorsConfiguration originPolicy = new CorsConfiguration();

    public MatchHandshakeInterceptor(BallService ballService, ObjectMapper json,
            @Value("${krikbuzz.cors.allowed-origins}") List<String> allowedOrigins) {
        this.ballService = ballService;
        this.json = json;
        this.originPolicy.setAllowedOriginPatterns(allowedOrigins);
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler handler,
            Map<String, Object> attributes) throws IOException {
        if (!originAllowed(request)) return reject(response, HttpStatus.FORBIDDEN, "Origin not allowed");

        MultiValueMap<String, String> q = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams();
        String matchId = single(q, "matchId");
        if (matchId == null || !MATCH_ID.matcher(matchId).matches()) {
            return reject(response, HttpStatus.BAD_REQUEST, "matchId is required (1-40 letters, digits, '-' or '_')");
        }
        String sinceRaw = q.containsKey("since") ? single(q, "since") : "0";
        if (sinceRaw == null || !SINCE.matcher(sinceRaw).matches()) {
            return reject(response, HttpStatus.BAD_REQUEST, "since must be a non-negative integer");
        }
        long since = Long.parseLong(sinceRaw);

        long serverLastSeq;
        try {
            serverLastSeq = ballService.score(matchId).lastSeq();
        } catch (ResponseStatusException e) {
            if (e.getStatusCode().value() == HttpStatus.NOT_FOUND.value()) {
                return reject(response, HttpStatus.NOT_FOUND, "Match not found: " + matchId);
            }
            throw e;
        } catch (DataAccessException | TransactionException e) {
            return reject(response, HttpStatus.SERVICE_UNAVAILABLE, "Service temporarily unavailable");
        }
        attributes.put(ATTR_MATCH_ID, matchId);
        attributes.put(ATTR_SINCE, since);
        attributes.put(ATTR_SERVER_LAST_SEQ, serverLastSeq);
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler handler,
            Exception exception) {
        // nothing to do
    }

    /** Same rule as Spring's own check: no Origin header (non-browser client), same-origin, or an allowed origin. */
    private boolean originAllowed(ServerHttpRequest request) {
        String origin = request.getHeaders().getOrigin();
        if (origin == null) return true;
        return WebUtils.isSameOrigin(request) || originPolicy.checkOrigin(origin) != null;
    }

    /** Value of a parameter that must appear exactly once, else null. */
    private static String single(MultiValueMap<String, String> q, String name) {
        List<String> v = q.get(name);
        return v != null && v.size() == 1 ? v.get(0) : null;
    }

    private boolean reject(ServerHttpResponse response, HttpStatus status, String message) throws IOException {
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        response.getBody().write(json.writeValueAsBytes(Map.of("error", message)));
        response.flush();
        return false;
    }
}
