package com.example.ragchat.web;

import com.example.ragchat.auth.AuthInterceptor;
import com.example.ragchat.config.LimitsProperties;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Per-client rate limit on the customer endpoints (chat and feedback). Answers HTTP 429 with {@code Retry-After}.
 * The admin endpoints are protected separately ({@link AdminAccess}); probes are never limited.
 *
 * <p>The client is the signed-in user when authentication is on (so one person cannot spread requests over addresses, and a
 * shared office address does not share one allowance), otherwise the client address. Registered by {@link CustomerAccess}.
 * It is an interceptor, not a servlet filter, so the paths it covers are matched exactly as the controllers are
 * (see {@link AuthInterceptor} for the bypass this avoids).
 *
 * <p>Spring runs interceptors a second time when a streamed answer finishes (an ASYNC dispatch). That pass is skipped: it used to
 * charge the caller twice for one question and, once the allowance was spent, to fail while trying to write a refusal into the
 * finished stream.
 */
public class RateLimitInterceptor implements HandlerInterceptor {

    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");

    private final LimitsProperties cfg;
    private final RateLimiter limiter;

    public RateLimitInterceptor(LimitsProperties cfg) {
        this.cfg = cfg;
        this.limiter = new RateLimiter(cfg.requestsPerMinute(), cfg.burst(), System::nanoTime);
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws IOException {
        if (!"POST".equals(req.getMethod()) || req.getDispatcherType() == DispatcherType.ASYNC) {
            return true;   // ASYNC is the container handing a finished stream back: that question was counted when it arrived
        }
        Object owner = req.getAttribute(AuthInterceptor.OWNER_ATTRIBUTE);
        if (owner == null && exempt(req)) {
            return true;
        }
        String key = owner != null ? "user:" + owner : "ip:" + clientKey(req, cfg.trustForwardedFor());
        long wait = limiter.tryAcquire(key);
        if (wait == 0) {
            return true;
        }
        res.setStatus(429);
        res.setHeader("Retry-After", Long.toString(wait));
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"Too many requests. Please wait a moment and try again.\"}");
        return false;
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
