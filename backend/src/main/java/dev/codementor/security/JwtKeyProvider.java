package dev.codementor.security;

import dev.codementor.config.AppProperties;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

// Supplies the HMAC-SHA256 signing key for JWTs from the JWT_SECRET environment variable.
// HS256 needs >= 256 bits, so shorter secrets are rejected. In dev, a random key is generated (tokens then do not
// survive restarts); in prod (app.security.require-jwt-secret=true) a missing secret stops the app at startup.
@Component
public class JwtKeyProvider {

    private static final Logger log = LoggerFactory.getLogger(JwtKeyProvider.class);

    private final SecretKey key;

    // Validates the configured secret or generates an ephemeral one in development.
    public JwtKeyProvider(AppProperties props) {
        String secret = props.security().jwtSecret();
        byte[] bytes;
        if (secret == null || secret.isBlank()) {
            if (props.security().requireJwtSecret()) {
                throw new IllegalStateException("JWT_SECRET must be set (>= 32 characters) in this profile");
            }
            bytes = new byte[32];
            new SecureRandom().nextBytes(bytes);
            log.warn("JWT_SECRET not set: generated an ephemeral signing key (tokens are invalid after restart)");
        } else {
            bytes = secret.getBytes(StandardCharsets.UTF_8);
            if (bytes.length < 32) {
                throw new IllegalStateException("JWT_SECRET must be at least 32 bytes for HS256");
            }
        }
        this.key = new SecretKeySpec(bytes, "HmacSHA256");
    }

    // The signing/verification key.
    public SecretKey key() {
        return key;
    }
}
