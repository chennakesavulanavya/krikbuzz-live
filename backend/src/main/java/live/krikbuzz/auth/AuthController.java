package live.krikbuzz.auth;

import jakarta.validation.Valid;
import live.krikbuzz.auth.AuthDtos.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final JwtService jwt;

    public AuthController(UserRepository users, PasswordEncoder encoder, JwtService jwt) {
        this.users = users;
        this.encoder = encoder;
        this.jwt = jwt;
    }

    /** Public signup always creates a FAN; admins cannot be created through this endpoint. */
    @PostMapping("/signup")
    public ResponseEntity<AuthResponse> signup(@Valid @RequestBody SignupRequest r) {
        String email = r.email().trim().toLowerCase();
        if (users.existsByEmailIgnoreCase(email) || users.existsByUsernameIgnoreCase(r.username())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Username or email already registered");
        }
        User u = users.save(new User(r.username(), email, encoder.encode(r.password()), Role.FAN));
        return ResponseEntity.status(HttpStatus.CREATED).body(respond(u));
    }

    @PostMapping("/login")
    public AuthResponse login(@Valid @RequestBody LoginRequest r) {
        User u = users.findByEmailIgnoreCase(r.email().trim()).orElse(null);
        // same error for unknown user and bad password: no account enumeration
        if (u == null || !encoder.matches(r.password(), u.getPasswordHash())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid email or password");
        }
        return respond(u);
    }

    @GetMapping("/me")
    public UserView me(@org.springframework.security.core.annotation.AuthenticationPrincipal AuthUser a) {
        User u = users.findById(a.id()).orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        return new UserView(u.getId(), u.getUsername(), u.getEmail(), u.getRole());
    }

    private AuthResponse respond(User u) {
        return new AuthResponse(jwt.issue(u), new UserView(u.getId(), u.getUsername(), u.getEmail(), u.getRole()));
    }
}
