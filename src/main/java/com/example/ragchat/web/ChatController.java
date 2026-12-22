package com.example.ragchat.web;

import com.example.ragchat.auth.AuthInterceptor;
import com.example.ragchat.chat.ChatMetrics;
import com.example.ragchat.chat.ChatRequest;
import com.example.ragchat.chat.ChatResult;
import com.example.ragchat.chat.ChatService;
import com.example.ragchat.chat.ConversationAccessException;
import com.example.ragchat.chat.RequestCancelledException;
import com.example.ragchat.chat.SessionLimitException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/v1")
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    private final ChatService chatService;
    private final RequestDeadline deadline;
    private final ChatMetrics metrics;

    public ChatController(ChatService chatService, RequestDeadline deadline, ChatMetrics metrics) {
        this.chatService = chatService;
        this.deadline = deadline;
        this.metrics = metrics;
    }

    /**
     * Streams the answer with Server-Sent Events (design doc, section 4.2): many {@code token} events, then one
     * {@code final} event carrying citations and flags. One virtual thread per request keeps waiting cheap. A request that
     * runs past its deadline is stopped and the stream ends with an {@code error} event (the status line is already 200).
     */
    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@RequestBody ChatRequest request,
            @RequestAttribute(name = AuthInterceptor.OWNER_ATTRIBUTE, required = false) String owner,
            @RequestAttribute(name = ChatAdmissionInterceptor.PERMIT_ATTRIBUTE, required = false) ChatAdmission.Permit permit) {
        SseEmitter emitter = new SseEmitter(120_000L);
        long arrived = System.nanoTime();
        AtomicBoolean firstTokenSent = new AtomicBoolean();
        deadline.runAsync(() -> {
            try {
                ChatResult result = chatService.chat(request, owner, token -> {
                    send(emitter, "token", Map.of("t", token));   // throws when the stream is closed, so a refused token is never counted
                    if (firstTokenSent.compareAndSet(false, true)) {
                        metrics.firstToken(System.nanoTime() - arrived);   // "accepted by the servlet response", not "seen by the client"
                    }
                }, release(permit));
                send(emitter, "final", result);
                emitter.complete();
            } catch (IllegalArgumentException e) {
                finishWithError(emitter, e.getMessage());
            } catch (ConversationAccessException e) {
                finishWithError(emitter, e.getMessage());   // an SSE stream is already 200 by now; the sync endpoint answers 403
            } catch (RequestCancelledException | UncheckedIOException e) {
                // The deadline passed (the stream was ended with an error event by onTimeout below) or the client went away:
                // nobody is waiting for this answer, so there is nothing to report.
                log.debug("Chat request stopped: {}", e.toString());
            } catch (SessionLimitException | DataAccessResourceFailureException | TransientDataAccessException e) {
                log.warn("Chat request refused: {}", e.toString());
                finishWithError(emitter, "The service is busy or temporarily unavailable. Please try again in a moment.");
            } catch (UncategorizedSQLException e) {
                if (ApiExceptionHandler.isLockTimeout(e)) {
                    log.warn("Chat request refused: {}", e.toString());
                    finishWithError(emitter, "The service is busy or temporarily unavailable. Please try again in a moment.");
                } else {
                    log.error("Chat request failed", e);
                    finishWithError(emitter, "Something went wrong. Please try again.");
                }
            } catch (Exception e) {
                log.error("Chat request failed", e);
                finishWithError(emitter, "Something went wrong. Please try again.");
            }
        }, () -> {
            log.warn("Chat request passed its deadline and was stopped");
            metrics.deadlineExceeded("stream");
            finishWithError(emitter, "That is taking too long right now. Please try again in a few seconds.");
        });
        return emitter;
    }

    /** Same pipeline, one JSON response (handy for scripts and tests). A request past its deadline is answered 503. */
    @PostMapping(value = "/chat/sync", produces = MediaType.APPLICATION_JSON_VALUE)
    public ChatResult chatSync(@RequestBody ChatRequest request,
            @RequestAttribute(name = AuthInterceptor.OWNER_ATTRIBUTE, required = false) String owner,
            @RequestAttribute(name = ChatAdmissionInterceptor.PERMIT_ATTRIBUTE, required = false) ChatAdmission.Permit permit) {
        try {
            return deadline.call(() -> chatService.chat(request, owner, token -> {}, release(permit)));
        } catch (RequestDeadlineException e) {
            metrics.deadlineExceeded("sync");   // answered 503 by ApiExceptionHandler
            throw e;
        }
    }

    /**
     * Gives the admission slot back early, when the request starts to wait for the model. Releasing twice is harmless,
     * so the interceptor still releases it at the end as before.
     */
    private static Runnable release(ChatAdmission.Permit permit) {
        return permit == null ? () -> { } : permit::release;
    }

    private static void send(SseEmitter emitter, String event, Object payload) {
        try {
            emitter.send(SseEmitter.event().name(event).data(payload, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            // IllegalStateException: the stream was already completed (deadline or client timeout), same meaning as a closed socket
            throw new UncheckedIOException(e instanceof IOException io ? io : new IOException(e)); // stop generating
        }
    }

    private static void finishWithError(SseEmitter emitter, String message) {
        try {
            send(emitter, "error", Map.of("message", message));
        } catch (RuntimeException ignored) {
            // client already gone
        }
        emitter.complete();
    }
}
