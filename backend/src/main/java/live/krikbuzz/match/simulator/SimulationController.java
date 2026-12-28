package live.krikbuzz.match.simulator;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Admin-only control of the demo simulator. Errors use the uniform {"error": "..."} body of ApiExceptionHandler. */
@RestController
@RequestMapping("/api/matches/{id}/simulate")
public class SimulationController {
    private final MatchSimulator simulator;
    private final ObjectMapper mapper;

    public SimulationController(MatchSimulator simulator, ObjectMapper mapper) {
        this.simulator = simulator;
        this.mapper = mapper;
    }

    /** Body {"action":"start"|"stop"}; an empty body (or no action) means start. */
    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    public SimulationStatus act(@PathVariable String id, @RequestBody(required = false) String body) {
        return switch (parseAction(body)) {
            case "start" -> simulator.start(id);
            default -> simulator.stop(id);
        };
    }

    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    public SimulationStatus status(@PathVariable String id) {
        return simulator.status(id);
    }

    private String parseAction(String body) {
        if (body == null || body.isBlank()) return "start";
        JsonNode n;
        try {
            n = mapper.readTree(body);
        } catch (JsonProcessingException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Malformed JSON body");
        }
        if (n == null || !n.isObject()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Body must be a JSON object");
        JsonNode a = n.get("action");
        if (a == null || a.isNull()) return "start";
        if (a.isTextual() && (a.asText().equals("start") || a.asText().equals("stop"))) return a.asText();
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "action must be \"start\" or \"stop\"");
    }
}
