package com.example.ragchat.web;

import com.example.ragchat.auth.JwtVerifier;
import com.example.ragchat.config.AdminAuthProperties;
import com.example.ragchat.config.AppProperties;
import com.example.ragchat.store.AdminAuditRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Guards /v1/admin/** (reindex, eval, stats, the kill switch, reviews). Secure by default, in one of two modes
 * (see {@link AdminAuthProperties}):
 * <ul>
 *   <li>{@code jwt}: every call needs a person's own bearer token. The operator role may do anything, the viewer role may only
 *       read. Nothing else opens these routes, not the shared token and not localhost.</li>
 *   <li>{@code token} with a token configured: every call needs header {@code X-Admin-Token} (compared in constant time).</li>
 *   <li>{@code token} without one: only loopback callers (the operator on the same machine / via port-forward) are allowed.</li>
 *   <li>a metrics token, if configured, reads the metrics and nothing else, so the scraper never holds the admin token.</li>
 * </ul>
 * Every call that is let in is written to the log and to the {@code admin_audit} table. A failure to write the table is
 * logged and does not stop the call: the kill switch must work when other things do not.
 */
@Configuration
public class AdminAccess implements WebMvcConfigurer, HandlerInterceptor {

    /** Request attribute: who is acting on an admin endpoint, for records of what was done. */
    public static final String ACTOR = "admin.actor";

    private static final String DETAIL = "admin.detail";
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");
    private static final Logger log = LoggerFactory.getLogger(AdminAccess.class);

    private final String token;
    private final String metricsToken;
    private final JwtVerifier verifier;   // null = token mode
    private final String operatorRole;
    private final String viewerRole;
    private final AdminAuditRepository audit;

    @Autowired
    public AdminAccess(AppProperties props, AdminAuthProperties admin, AdminAuditRepository audit) {
        this.token = props.adminToken() == null ? "" : props.adminToken().strip();
        this.metricsToken = props.metricsToken() == null ? "" : props.metricsToken().strip();
        boolean jwt = admin != null && admin.jwtEnabled();
        this.verifier = jwt ? verifier(admin) : null;
        this.operatorRole = jwt ? admin.operatorRole().strip() : "";
        this.viewerRole = jwt ? admin.viewerRole().strip() : "";
        this.audit = audit;
        if (jwt) {
            log.info("Operator endpoints require a personal bearer token ({})", admin.jwt().algorithm());
        }
    }

    /** Shared-token mode with no audit table, for tests of the gate itself. */
    public AdminAccess(AppProperties props) {
        this(props, null, null);
    }

    private static JwtVerifier verifier(AdminAuthProperties admin) {
        try {
            return JwtVerifier.readingRoles(admin.jwt(), admin.rolesClaim());
        } catch (IllegalStateException e) {   // the verifier names the customer settings; these are the operators'
            throw new IllegalStateException(e.getMessage().replace("app.auth.", "app.admin-auth."), e);
        }
    }

    /** Adds what was done to the audit record of the current request, when there is one. */
    static void detail(String detail) {
        RequestAttributes request = RequestContextHolder.getRequestAttributes();
        if (request != null) {
            request.setAttribute(DETAIL, detail, RequestAttributes.SCOPE_REQUEST);
        }
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/v1/admin/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws Exception {
        if (isScrape(req, handler)) {
            return true;
        }
        if (verifier != null) {
            return signedIn(req, res);
        }
        if (permits(req.getHeader("X-Admin-Token"), req.getRemoteAddr())) {
            req.setAttribute(ACTOR, token.isEmpty() ? "local" : "shared-token");
            return true;
        }
        return refuse(res, token.isEmpty() ? HttpServletResponse.SC_FORBIDDEN : HttpServletResponse.SC_UNAUTHORIZED,
                "admin access denied");
    }

    private boolean signedIn(HttpServletRequest req, HttpServletResponse res) throws IOException {
        List<String> headers = Collections.list(req.getHeaders("Authorization"));
        String value = headers.size() == 1 ? headers.get(0) : "";
        if (!value.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return refuse(res, HttpServletResponse.SC_UNAUTHORIZED, "admin access denied");
        }
        JwtVerifier.Result result = verifier.verify(value.substring(7), Instant.now());
        if (!result.ok()) {
            log.warn("Refused an admin request: token {}", result.failure());
            return result.failure() == JwtVerifier.Failure.KEY_UNAVAILABLE
                    ? refuse(res, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "sign-in is temporarily unavailable")
                    : refuse(res, HttpServletResponse.SC_UNAUTHORIZED, "admin access denied");
        }
        JwtVerifier.Caller caller = result.caller();
        boolean allowed = caller.roles().contains(operatorRole)
                || "GET".equals(req.getMethod()) && !viewerRole.isEmpty() && caller.roles().contains(viewerRole);
        if (!allowed) {
            log.warn("Refused an admin request by {}: {} {} is not allowed by their roles", caller.subject(), req.getMethod(),
                    req.getRequestURI());
            return refuse(res, HttpServletResponse.SC_FORBIDDEN, "your role does not allow this");
        }
        req.setAttribute(ACTOR, caller.subject());
        return true;
    }

    private static boolean refuse(HttpServletResponse res, int status, String error) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"" + error + "\"}");
        return false;
    }

    @Override
    public void afterCompletion(HttpServletRequest req, HttpServletResponse res, Object handler, Exception failure) {
        if (!(req.getAttribute(ACTOR) instanceof String actor)) {
            return;   // the metrics scrape
        }
        String action = req.getMethod() + " " + req.getRequestURI();
        String detail = (String) req.getAttribute(DETAIL);
        int status = failure == null ? res.getStatus() : HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
        log.info("Admin call by {}: {} -> {}{}", actor, action, status, detail == null ? "" : " (" + detail + ")");
        if (audit != null) {
            try {
                audit.record(actor, action, detail, status);
            } catch (RuntimeException e) {
                log.error("Admin call by {} ({} -> {}) is NOT in the audit table: {}", actor, action, status, e.toString());
            }
        }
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
