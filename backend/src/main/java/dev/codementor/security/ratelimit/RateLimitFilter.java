package dev.codementor.security.ratelimit;

import dev.codementor.config.AppProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

// Applies rate limits after authentication:
//   * auth endpoints        -> token bucket per client IP (slows down credential stuffing)
//   * LLM-backed endpoints  -> token bucket per user + daily cap per user (protects free-tier quotas)
// Rejected requests get HTTP 429 with Retry-After; allowed ones get X-RateLimit-Remaining.
public class RateLimitFilter extends OncePerRequestFilter {

    private final RateLimiter limiter;
    private final AppProperties.RateLimit cfg;

    // Built by SecurityConfig (not a @Component, so it is not also registered as a plain servlet filter).
    public RateLimitFilter(RateLimiter limiter, AppProperties.RateLimit cfg) {
        this.limiter = limiter;
        this.cfg = cfg;
    }

    // Classifies the request and enforces the matching limit.
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!cfg.enabled() || "OPTIONS".equals(request.getMethod())) {
            chain.doFilter(request, response);
            return;
        }
        String path = request.getRequestURI();
        if (path.startsWith("/api/auth/login") || path.startsWith("/api/auth/register")) {
            RateLimitDecision d = limiter.tryConsume("auth:ip:" + request.getRemoteAddr(), cfg.auth());
            if (!reject(response, d)) {
                chain.doFilter(request, response);
            }
            return;
        }
        if (isLlmEndpoint(path, request.getMethod())) {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            String user = auth == null ? "anon:" + request.getRemoteAddr() : auth.getName();
            RateLimitDecision d = limiter.tryConsume("llm:user:" + user, cfg.llm());
            if (reject(response, d)) {
                return;
            }
            if (!limiter.tryDailyQuota("llm:user:" + user, cfg.dailyLlmRequests())) {
                response.setStatus(429);
                response.setHeader("Retry-After", "3600");
                response.setContentType("application/json");
                response.getWriter().write("{\"title\":\"Too Many Requests\",\"status\":429,\"detail\":\"Daily request limit reached\"}");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    // Endpoints that call an LLM or do heavy retrieval.
    static boolean isLlmEndpoint(String path, String method) {
        return "POST".equals(method)
                && (path.startsWith("/api/chat") || path.startsWith("/api/agent") || path.startsWith("/api/search"));
    }

    // Writes a 429 when the decision is a rejection; returns true if the request was rejected.
    private static boolean reject(HttpServletResponse response, RateLimitDecision d) throws IOException {
        if (d.allowed()) {
            response.setHeader("X-RateLimit-Remaining", Long.toString(d.remaining()));
            return false;
        }
        response.setStatus(429);
        response.setHeader("Retry-After", Long.toString(Math.max(1, (d.retryAfterMs() + 999) / 1000)));
        response.setContentType("application/json");
        response.getWriter().write("{\"title\":\"Too Many Requests\",\"status\":429,\"detail\":\"Rate limit exceeded\"}");
        return true;
    }
}
