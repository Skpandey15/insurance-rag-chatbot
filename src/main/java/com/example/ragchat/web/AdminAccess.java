package com.example.ragchat.web;

import com.example.ragchat.config.AppProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Guards /v1/admin/** (reindex, eval, stats). Secure by default:
 * <ul>
 *   <li>token configured: every call needs header {@code X-Admin-Token} (compared in constant time);</li>
 *   <li>no token: only loopback callers (the operator on the same machine / via port-forward) are allowed.</li>
 *   <li>a metrics token, if configured, reads the metrics and nothing else, so the scraper never holds the admin token.</li>
 * </ul>
 * This is a shared-secret stopgap for a demo, not real authN/Z. Production wants SSO/mTLS in front of these routes.
 */
@Configuration
public class AdminAccess implements WebMvcConfigurer, HandlerInterceptor {

    /** Request attribute: who is acting on an admin endpoint, for records of what was done. */
    public static final String ACTOR = "admin.actor";

    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");

    private final String token;
    private final String metricsToken;

    public AdminAccess(AppProperties props) {
        this.token = props.adminToken() == null ? "" : props.adminToken().strip();
        this.metricsToken = props.metricsToken() == null ? "" : props.metricsToken().strip();
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/v1/admin/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws Exception {
        if (permits(req.getHeader("X-Admin-Token"), req.getRemoteAddr())) {
            req.setAttribute(ACTOR, token.isEmpty() ? "local" : "shared-token");
            return true;
        }
        if (isScrape(req, handler)) {
            return true;
        }
        res.setStatus(token.isEmpty() ? HttpServletResponse.SC_FORBIDDEN : HttpServletResponse.SC_UNAUTHORIZED);
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"admin access denied\"}");
        return false;
    }

    boolean permits(String presentedToken, String remoteAddr) {
        if (token.isEmpty()) {
            return remoteAddr != null && LOOPBACK.contains(remoteAddr);
        }
        return matches(token, presentedToken);
    }

    /** The metrics token opens one handler for one method. It is judged by the handler reached, not by how the path is spelt. */
    private boolean isScrape(HttpServletRequest req, Object handler) {
        String authorization = req.getHeader("Authorization");
        return !metricsToken.isEmpty()
                && "GET".equals(req.getMethod())
                && handler instanceof HandlerMethod method
                && method.getBeanType() == MetricsController.class
                && authorization != null
                && authorization.startsWith("Bearer ")
                && matches(metricsToken, authorization.substring("Bearer ".length()));
    }

    private static boolean matches(String expected, String presented) {
        return presented != null
                && MessageDigest.isEqual(
                        presented.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8));
    }
}
