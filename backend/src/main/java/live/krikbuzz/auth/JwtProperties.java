package live.krikbuzz.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("krikbuzz.jwt")
public record JwtProperties(String secret, long expiryMinutes) {
    public JwtProperties {
        if (secret == null || secret.getBytes().length < 32) {
            throw new IllegalStateException("JWT_SECRET must be set and at least 32 bytes long");
        }
    }
}
