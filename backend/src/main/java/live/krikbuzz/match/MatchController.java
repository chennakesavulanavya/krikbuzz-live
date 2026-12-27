package live.krikbuzz.match;

import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/matches/{id}")
public class MatchController {
    static final int MAX_PAGE = 1000;
    private final BallService service;

    public MatchController(BallService service) {
        this.service = service;
    }

    /** Ordered replay of deliveries with seq > since. Clients page by passing the last seq they received. */
    @GetMapping("/balls")
    public Map<String, Object> balls(@PathVariable String id, @RequestParam(defaultValue = "0") long since,
            @RequestParam(defaultValue = "500") int limit) {
        if (since < 0) throw new org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST, "since must be >= 0");
        List<BallView> list = service.since(id, since, Math.min(Math.max(limit, 1), MAX_PAGE)).stream().map(BallView::of).toList();
        return Map.of("matchId", id, "since", since, "balls", list);
    }

    @GetMapping("/score")
    public BallService.ScoreView score(@PathVariable String id) {
        return service.score(id);
    }

    /** Admin-only manual scoring. */
    @PostMapping("/balls")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<BallView> record(@PathVariable String id, @Valid @RequestBody BallInput in) {
        return ResponseEntity.status(HttpStatus.CREATED).body(BallView.of(service.record(id, in)));
    }
}
