package com.example.ragchat.web;

import com.example.ragchat.store.ConversationRepository;
import java.util.Map;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1")
public class FeedbackController {

    public record FeedbackRequest(String messageId, int rating, String comment) {}

    private final ConversationRepository conversations;

    public FeedbackController(ConversationRepository conversations) {
        this.conversations = conversations;
    }

    /** rating: 1 = thumbs up, -1 = thumbs down. Thumbs-down answers become candidates for the golden set. */
    @PostMapping("/feedback")
    public ResponseEntity<Map<String, String>> feedback(@RequestBody FeedbackRequest req) {
        if (req.messageId() == null || (req.rating() != 1 && req.rating() != -1)) {
            return ResponseEntity.badRequest().body(Map.of("error", "messageId and rating (1 or -1) are required"));
        }
        try {
            String comment = req.comment() == null ? null : req.comment().substring(0, Math.min(500, req.comment().length()));
            conversations.saveFeedback(req.messageId(), req.rating(), comment);
            return ResponseEntity.ok(Map.of("status", "ok"));
        } catch (DataIntegrityViolationException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "unknown messageId"));
        }
    }
}
