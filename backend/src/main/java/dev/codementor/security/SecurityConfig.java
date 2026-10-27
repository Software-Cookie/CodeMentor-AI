package dev.codementor.security;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import dev.codementor.config.AppProperties;
import dev.codementor.security.ratelimit.InMemoryRateLimiter;
import jakarta.servlet.DispatcherType;
import dev.codementor.security.ratelimit.RateLimitFilter;
import dev.codementor.security.ratelimit.RateLimiter;
import dev.codementor.security.ratelimit.RedisRateLimiter;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authorization.AuthorityAuthorizationManager;
import org.springframework.security.authorization.AuthorizationManagers;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

// Spring Security setup: stateless JWT resource server, scope-based access (api vs mcp), roles, CORS, rate limits.
@Configuration
public class SecurityConfig {

    // The HTTP security rules. Everything not explicitly allowed is denied.
    // Only created for web applications (the eval harness runs without a web server).
    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public SecurityFilterChain securityFilterChain(HttpSecurity http, AppProperties props, RateLimiter rateLimiter,
                                                   JwtDecoder decoder) throws Exception {
        boolean publicMetrics = props.security().publicMetrics();
        http
                .csrf(AbstractHttpConfigurer::disable) // no cookies: tokens travel in the Authorization header
                .cors(c -> c.configurationSource(corsSource(props)))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> {
                    // SSE/async responses complete on an ASYNC dispatch of an already-authorised request.
                    auth.dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll();
                    auth.requestMatchers(HttpMethod.OPTIONS, "/**").permitAll();
                    auth.requestMatchers(HttpMethod.POST, "/api/auth/register", "/api/auth/login").permitAll();
                    auth.requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info", "/error").permitAll();
                    if (publicMetrics) {
                        auth.requestMatchers("/actuator/prometheus").permitAll();
                    }
                    auth.requestMatchers("/actuator/**").hasRole("ADMIN");
                    auth.requestMatchers("/mcp", "/mcp/**").hasAuthority("SCOPE_mcp");
                    auth.requestMatchers("/api/admin/**").access(AuthorizationManagers.allOf(
                            AuthorityAuthorizationManager.<RequestAuthorizationContext>hasRole("ADMIN"),
                            AuthorityAuthorizationManager.<RequestAuthorizationContext>hasAuthority("SCOPE_api")));
                    auth.requestMatchers("/api/**").hasAuthority("SCOPE_api");
                    auth.anyRequest().denyAll();
                })
                .oauth2ResourceServer(o -> o.jwt(j -> j.decoder(decoder).jwtAuthenticationConverter(authenticationConverter())))
                .addFilterAfter(new RateLimitFilter(rateLimiter, props.rateLimit()), BearerTokenAuthenticationFilter.class);
        return http.build();
    }

    // Verifies HS256 signatures with our key, plus expiry and issuer. Tokens with alg=none or another algorithm
    // are rejected because the decoder is pinned to a single MAC algorithm.
    @Bean
    public JwtDecoder jwtDecoder(JwtKeyProvider keys, AppProperties props) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(keys.key()).macAlgorithm(MacAlgorithm.HS256).build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(props.security().issuer()));
        return decoder;
    }

    // Signs tokens with the same symmetric key.
    @Bean
    public JwtEncoder jwtEncoder(JwtKeyProvider keys) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(keys.key()));
    }

    // BCrypt with the default cost factor (10): deliberately slow to make offline cracking expensive.
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    // Redis-backed limiter when Redis is enabled, otherwise in-memory.
    @Bean
    public RateLimiter rateLimiter(AppProperties props, ObjectProvider<StringRedisTemplate> redis) {
        if (props.redis().enabled()) {
            return new RedisRateLimiter(redis.getObject());
        }
        return new InMemoryRateLimiter(Clock.systemUTC());
    }

    // Maps JWT claims to authorities: role -> ROLE_USER/ROLE_ADMIN, scope -> SCOPE_api/SCOPE_mcp.
    static Converter<Jwt, AbstractAuthenticationToken> authenticationConverter() {
        return jwt -> {
            List<GrantedAuthority> authorities = new ArrayList<>();
            String role = jwt.getClaimAsString("role");
            if (role != null) {
                authorities.add(new SimpleGrantedAuthority("ROLE_" + role));
            }
            String scope = jwt.getClaimAsString("scope");
            if (scope != null) {
                for (String s : scope.split(" ")) {
                    authorities.add(new SimpleGrantedAuthority("SCOPE_" + s));
                }
            }
            return new JwtAuthenticationToken(jwt, authorities, jwt.getSubject());
        };
    }

    // CORS locked to the configured frontend origins (e.g. the Cloudflare Pages URL).
    private static CorsConfigurationSource corsSource(AppProperties props) {
        CorsConfiguration cfg = new CorsConfiguration();
        cfg.setAllowedOrigins(props.security().corsAllowedOrigins());
        cfg.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        cfg.setAllowedHeaders(List.of("Authorization", "Content-Type", "Accept", "Mcp-Session-Id", "Last-Event-ID"));
        cfg.setExposedHeaders(List.of("Retry-After", "X-RateLimit-Remaining", "Mcp-Session-Id"));
        cfg.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", cfg);
        return source;
    }
}
