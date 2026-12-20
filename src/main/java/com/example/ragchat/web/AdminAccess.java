package com.example.ragchat.web;

import com.example.ragchat.config.AppProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Guards /v1/admin/** (reindex, eval, stats). Secure by default:
 * <ul>
 *   <li>token configured: every call needs header {@code X-Admin-Token} (compared in constant time);</li>
 *   <li>no token: only loopback callers (the operator on the same machine / via port-forward) are allowed.</li>
 * </ul>
 * This is a shared-secret stopgap for a demo, not real authN/Z. Production wants SSO/mTLS in front of these routes.
 */
@Configuration
public class AdminAccess implements WebMvcConfigurer, HandlerInterceptor {

    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");

    private final String token;

    public AdminAccess(AppProperties props) {
        this.token = props.adminToken() == null ? "" : props.adminToken().strip();
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/v1/admin/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws Exception {
        if (permits(req.getHeader("X-Admin-Token"), req.getRemoteAddr())) {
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
        return presentedToken != null
                && MessageDigest.isEqual(
                        presentedToken.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8));
    }
}
