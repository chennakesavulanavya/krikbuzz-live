package live.krikbuzz.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/** Creates the initial admin from ADMIN_EMAIL / ADMIN_PASSWORD env vars, if both are set and the email is unused. */
@Component
public class AdminSeeder implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(AdminSeeder.class);
    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final String email;
    private final String password;
    private final String username;

    public AdminSeeder(UserRepository users, PasswordEncoder encoder,
            @Value("${krikbuzz.admin.email:}") String email,
            @Value("${krikbuzz.admin.password:}") String password,
            @Value("${krikbuzz.admin.username:admin}") String username) {
        this.users = users; this.encoder = encoder; this.email = email; this.password = password; this.username = username;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (email.isBlank() || password.isBlank()) return;
        if (users.existsByEmailIgnoreCase(email)) return;
        users.save(new User(username, email.toLowerCase(), encoder.encode(password), Role.ADMIN));
        log.info("Seeded admin account {}", username);
    }
}
