package com.example.ragchat.web;

import com.example.ragchat.auth.AuthInterceptor;
import com.example.ragchat.chat.ChatRequest;
import com.example.ragchat.chat.ChatResult;
import com.example.ragchat.chat.ChatService;
import com.example.ragchat.chat.ConversationAccessException;
import com.example.ragchat.chat.SessionLimitException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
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

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    /**
     * Streams the answer with Server-Sent Events (design doc, section 4.2): many {@code token} events, then one
     * {@code final} event carrying citations and flags. One virtual thread per request keeps waiting cheap.
     */
    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@RequestBody ChatRequest request,
            @RequestAttribute(name = AuthInterceptor.OWNER_ATTRIBUTE, required = false) String owner) {
        SseEmitter emitter = new SseEmitter(120_000L);
        Thread.ofVirtual().name("chat-", 0).start(() -> {
            try {
                ChatResult result = chatService.chat(request, owner, token -> send(emitter, "token", Map.of("t", token)));
                send(emitter, "final", result);
                emitter.complete();
            } catch (IllegalArgumentException e) {
                finishWithError(emitter, e.getMessage());
            } catch (ConversationAccessException e) {
                finishWithError(emitter, e.getMessage());   // an SSE stream is already 200 by now; the sync endpoint answers 403
            } catch (SessionLimitException | DataAccessResourceFailureException | TransientDataAccessException e) {
                log.warn("Chat request refused: {}", e.toString());
                finishWithError(emitter, "The service is busy or temporarily unavailable. Please try again in a moment.");
            } catch (Exception e) {
                log.error("Chat request failed", e);
                finishWithError(emitter, "Something went wrong. Please try again.");
            }
        });
        return emitter;
    }

    /** Same pipeline, one JSON response (handy for scripts and tests). */
    @PostMapping(value = "/chat/sync", produces = MediaType.APPLICATION_JSON_VALUE)
    public ChatResult chatSync(@RequestBody ChatRequest request,
            @RequestAttribute(name = AuthInterceptor.OWNER_ATTRIBUTE, required = false) String owner) {
        return chatService.chat(request, owner, token -> {});
    }

    private static void send(SseEmitter emitter, String event, Object payload) {
        try {
            emitter.send(SseEmitter.event().name(event).data(payload, MediaType.APPLICATION_JSON));
        } catch (IOException e) {
            throw new UncheckedIOException(e); // client went away: stop generating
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
