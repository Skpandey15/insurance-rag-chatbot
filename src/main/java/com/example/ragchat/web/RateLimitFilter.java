package com.example.ragchat.web;

import com.example.ragchat.config.LimitsProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Per-client rate limit on the customer endpoints (chat and feedback). Answers HTTP 429 with {@code Retry-After}.
 * The admin endpoints are protected separately ({@link AdminAccess}); probes are never limited.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");

    private final LimitsProperties cfg;
    private final RateLimiter limiter;

    public RateLimitFilter(LimitsProperties cfg) {
        this.cfg = cfg;
        this.limiter = new RateLimiter(cfg.requestsPerMinute(), cfg.burst(), System::nanoTime);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        String path = req.getRequestURI();
        boolean customerEndpoint = path.equals("/v1/chat") || path.equals("/v1/chat/sync") || path.equals("/v1/feedback");
        return !"POST".equals(req.getMethod()) || !customerEndpoint;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        if (exempt(req)) {
            chain.doFilter(req, res);
            return;
        }
        long wait = limiter.tryAcquire(clientKey(req, cfg.trustForwardedFor()));
        if (wait == 0) {
            chain.doFilter(req, res);
            return;
        }
        res.setStatus(429);
        res.setHeader("Retry-After", Long.toString(wait));
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"Too many requests. Please wait a moment and try again.\"}");
    }

    private boolean exempt(HttpServletRequest req) {
        return cfg.exemptLoopback()
                && req.getHeader("X-Forwarded-For") == null
                && req.getRemoteAddr() != null
                && LOOPBACK.contains(req.getRemoteAddr());
    }

    /** The address we count against. Behind our own proxy the last X-Forwarded-For value is the one it appended. */
    static String clientKey(HttpServletRequest req, boolean trustForwardedFor) {
        if (trustForwardedFor) {
            String xff = req.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                String[] parts = xff.split(",");
                return parts[parts.length - 1].trim();
            }
        }
        return req.getRemoteAddr();
    }
}
