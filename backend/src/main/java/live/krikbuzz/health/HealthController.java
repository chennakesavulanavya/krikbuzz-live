package live.krikbuzz.health;

import java.time.Instant;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** GET /api/health - liveness plus a real database round-trip. */
@RestController
public class HealthController {
    private final DataSource dataSource;

    public HealthController(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @GetMapping("/api/health")
    public ResponseEntity<Map<String, Object>> health() {
        boolean dbUp;
        try (var c = dataSource.getConnection()) {
            dbUp = c.isValid(2);
        } catch (Exception e) {
            dbUp = false;
        }
        var body = Map.<String, Object>of(
                "status", dbUp ? "ok" : "degraded",
                "database", dbUp ? "up" : "down",
                "time", Instant.now().toString());
        return dbUp ? ResponseEntity.ok(body) : ResponseEntity.status(503).body(body);
    }
}
