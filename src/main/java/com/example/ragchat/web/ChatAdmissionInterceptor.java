package com.example.ragchat.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Puts {@link ChatAdmission} in front of the chat endpoints. A request that finds the service saturated is answered here,
 * with HTTP 429 and {@code Retry-After}, and never reaches the controller: no body is read, no retrieval or embedding runs, no
 * database connection is taken. Registered by {@link ChatAdmissionConfig}, after the caller check and the per-client rate limit
 * (a request that is refused there never takes a slot).
 *
 * <p>The slot is held until the request is completely finished: for the synchronous endpoint until the response is written, for
 * the streaming endpoint until the stream ends. {@link #afterCompletion} is called by Spring in both cases, including when the
 * handler threw. For a streaming request Spring calls {@code preHandle} a second time when it dispatches the finished stream
 * back to the container; that second call must not take another slot, which is why the permit is kept as a request attribute.
 */
public class ChatAdmissionInterceptor implements HandlerInterceptor {

    static final String PERMIT_ATTRIBUTE = "ragchat.admission.permit";

    /** Honest about the cause (the service is busy, not broken) and about the outcome (nothing was started or stored). */
    static final String BUSY_MESSAGE =
            "The service is busy answering other questions right now. Your question was not processed and nothing was saved; "
                    + "please try again in a moment.";

    private final ChatAdmission admission;

    public ChatAdmissionInterceptor(ChatAdmission admission) {
        this.admission = admission;
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws IOException {
        if (!"POST".equals(req.getMethod())) {
            return true;   // only a POST answers a question; anything else is refused by the mapping itself
        }
        if (req.getAttribute(PERMIT_ATTRIBUTE) != null) {
            return true;   // the re-dispatch of a streaming request that already holds its slot
        }
        Optional<ChatAdmission.Permit> permit = admission.tryAdmit();
        if (permit.isEmpty()) {
            res.setStatus(429);
            res.setHeader("Retry-After", Integer.toString(admission.retryAfterSeconds()));
            res.setContentType("application/json");
            res.getWriter().write("{\"error\":\"" + BUSY_MESSAGE + "\"}");
            return false;
        }
        req.setAttribute(PERMIT_ATTRIBUTE, permit.get());
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest req, HttpServletResponse res, Object handler, Exception ex) {
        Object permit = req.getAttribute(PERMIT_ATTRIBUTE);
        if (permit instanceof ChatAdmission.Permit p) {
            req.removeAttribute(PERMIT_ATTRIBUTE);
            p.release();
        }
    }
}
