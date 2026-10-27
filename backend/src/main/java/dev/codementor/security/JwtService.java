package dev.codementor.security;

import dev.codementor.config.AppProperties;
import java.time.Duration;
import java.time.Instant;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

// Issues signed JWTs. Two scopes implement least privilege:
//   scope "api" -> normal web/API session token (short TTL)
//   scope "mcp" -> long-lived token that can ONLY call the MCP endpoint (for Claude Code / Gemini CLI config files)
@Service
public class JwtService {

    private final JwtEncoder encoder;
    private final AppProperties.Security cfg;

    // Uses the Nimbus encoder configured in SecurityConfig.
    public JwtService(JwtEncoder encoder, AppProperties props) {
        this.encoder = encoder;
        this.cfg = props.security();
    }

    // Token for the web UI / REST API.
    public String issueApiToken(AppUser user) {
        return issue(user, "api", cfg.tokenTtl());
    }

    // Token restricted to /mcp.
    public String issueMcpToken(AppUser user) {
        return issue(user, "mcp", cfg.mcpTokenTtl());
    }

    // Signs a token with HS256; the header algorithm is fixed, and the decoder only accepts HS256 (no alg=none).
    private String issue(AppUser user, String scope, Duration ttl) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(cfg.issuer())
                .subject(Long.toString(user.id()))
                .issuedAt(now)
                .expiresAt(now.plus(ttl))
                .claim("email", user.email())
                .claim("role", user.role().name())
                .claim("scope", scope)
                .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }
}
