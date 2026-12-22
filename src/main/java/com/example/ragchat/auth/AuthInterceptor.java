package com.example.ragchat.auth;

import com.example.ragchat.config.AuthProperties;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Requires a valid bearer token on the customer endpoints when {@code app.auth.mode=jwt}; does nothing when it is {@code off}.
 *
 * <p>It is an interceptor, registered by {@link com.example.ragchat.web.CustomerAccess}, and not a servlet filter, on purpose:
 * Spring decides which controller handles a request from the DECODED path, so a filter that compares the raw URI to a fixed
 * string can be walked around with {@code /v1/%63hat/sync} (found and fixed on 2026-12-20, see the README). An interceptor
 * is chosen by the same path matching as the controller, so there is no gap between "what is protected" and "what is served".
 *
 * <p>On success the caller's opaque owner id is stored as a request attribute for the rate limiter and the controllers.
 * The token is never logged, and the client is told only "invalid token", never which check failed.
 */
public class AuthInterceptor implements HandlerInterceptor {

    public static final String OWNER_ATTRIBUTE = "ragchat.owner";

    private static final Logger log = LoggerFactory.getLogger(AuthInterceptor.class);
    private static final String CHALLENGE = "Bearer realm=\"rag-chat\"";

    private final JwtVerifier verifier;       // null = authentication is off
    private final Supplier<Instant> clock;

    public AuthInterceptor(AuthProperties props) {
        this(props, Instant::now);
    }

    AuthInterceptor(AuthProperties props, Supplier<Instant> clock) {
        this.verifier = props.jwtEnabled() ? new JwtVerifier(props.jwt()) : null;
        this.clock = clock;
        if (verifier != null) {
            log.info("Caller authentication is ON (bearer tokens, {})", props.jwt().algorithm());
        } else {
            log.warn("Caller authentication is OFF: anyone who can reach /v1/chat may use it");
        }
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws IOException {
        if (verifier == null || req.getDispatcherType() == DispatcherType.ASYNC) {
            // ASYNC is the container handing a finished stream back (a client cannot ask for it): the caller was checked when the
            // request arrived, and a token that expired while the answer streamed must not append a refusal to it
            return true;
        }
        List<String> headers = Collections.list(req.getHeaders("Authorization"));
        if (headers.isEmpty()) {
            return refuse(res, false);
        }
        String value = headers.get(0);
        // Exactly one Authorization header (two could be read differently by a proxy and by us) with the Bearer scheme.
        if (headers.size() != 1 || value.length() < 8 || !value.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return refuse(res, true);
        }
        JwtVerifier.Result result = verifier.verify(value.substring(7), clock.get());
        if (!result.ok()) {
            log.info("Refused a request: token {}", result.failure());
            if (result.failure() == JwtVerifier.Failure.KEY_UNAVAILABLE) {
                return unavailable(res);   // the caller may be fine: do not tell a valid session to sign in again
            }
            return refuse(res, true);
        }
        req.setAttribute(OWNER_ATTRIBUTE, result.caller().owner());
        return true;
    }

    /** The identity provider's keys could not be read (and none are cached): a server-side problem, so 503 and not 401. */
    private static boolean unavailable(HttpServletResponse res) throws IOException {
        res.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        res.setHeader("Retry-After", "5");
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"Sign-in is temporarily unavailable. Please try again in a moment.\"}");
        return false;
    }

    private static boolean refuse(HttpServletResponse res, boolean tokenPresented) throws IOException {
        res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        res.setHeader("WWW-Authenticate", tokenPresented ? CHALLENGE + ", error=\"invalid_token\"" : CHALLENGE);
        res.setContentType("application/json");
        res.getWriter().write(tokenPresented
                ? "{\"error\":\"Your session is not valid or has expired. Please sign in again.\"}"
                : "{\"error\":\"Please sign in to use the chat.\"}");
        return false;
    }
}
