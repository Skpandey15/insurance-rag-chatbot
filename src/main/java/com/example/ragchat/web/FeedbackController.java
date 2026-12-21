package com.example.ragchat.web;

import com.example.ragchat.auth.AuthInterceptor;
import com.example.ragchat.chat.ChatMetrics;
import com.example.ragchat.guard.PiiRedactor;
import com.example.ragchat.store.ConversationRepository;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1")
public class FeedbackController {

    public record FeedbackRequest(String messageId, int rating, String comment) {}

    private static final int MAX_COMMENT_CHARS = 500;
    private static final int MAX_REDACTION_INPUT_CHARS = 10 * MAX_COMMENT_CHARS;

    private final ConversationRepository conversations;
    private final PiiRedactor redactor;
    private final ChatMetrics metrics;

    /** For tests that have no metrics registry: the meters go nowhere. */
    public FeedbackController(ConversationRepository conversations, PiiRedactor redactor) {
        this(conversations, redactor, ChatMetrics.noop());
    }

    @Autowired
    public FeedbackController(ConversationRepository conversations, PiiRedactor redactor, ChatMetrics metrics) {
        this.conversations = conversations;
        this.redactor = redactor;
        this.metrics = metrics;
    }

    /** rating: 1 = thumbs up, -1 = thumbs down. Thumbs-down answers become candidates for the golden set. */
    @PostMapping("/feedback")
    public ResponseEntity<Map<String, String>> feedback(@RequestBody FeedbackRequest req,
            @RequestAttribute(name = AuthInterceptor.OWNER_ATTRIBUTE, required = false) String owner) {
        if (req.messageId() == null || (req.rating() != 1 && req.rating() != -1)) {
            return ResponseEntity.badRequest().body(Map.of("error", "messageId and rating (1 or -1) are required"));
        }
        if (owner != null) {   // signed-in callers may only rate answers from their own conversations
            var ref = conversations.findOwnerOfMessage(req.messageId());
            if (ref.isEmpty()) {
                return ResponseEntity.badRequest().body(Map.of("error", "unknown messageId"));
            }
            if (!owner.equals(ref.get().owner())) {
                return ResponseEntity.status(403).body(Map.of("error", "This message belongs to another user."));
            }
        }
        try {
            conversations.saveFeedback(req.messageId(), req.rating(), storableComment(req.comment()));
            metrics.feedback(req.rating());
            return ResponseEntity.ok(Map.of("status", "ok"));
        } catch (DataIntegrityViolationException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "unknown messageId"));
        }
    }

    /**
     * A customer's free-text comment may contain a phone number, an email or a policy number, like any other message.
     * Redact first, then cut to length (cutting first at 500 could leave half an identifier that no longer matches a pattern).
     *
     * <p>But the text handed to the redactor is first cut at {@link #MAX_REDACTION_INPUT_CHARS}, ten times the final limit. Nothing
     * limits the size of a request body, and until 2026-12-21 the redactor's cost grew with the SQUARE of the text (40,000 characters
     * took 5 to 33 seconds), so one comment of a few hundred kilobytes could keep a CPU busy for hours; the patterns are linear now
     * (PiiRedactorCostTest) and this keeps the work bounded whatever a pattern does in future. It cannot leak: redaction shortens text by
     * at most a factor of 3 or 4 (an address of about 30 characters becomes "[ADDRESS]"), so the 500 characters that are kept always
     * come from well before the cut at 5,000, and a half identifier left at that cut lies beyond them.
     */
    String storableComment(String comment) {
        if (comment == null) {
            return null;
        }
        String bounded = comment.length() <= MAX_REDACTION_INPUT_CHARS ? comment : comment.substring(0, MAX_REDACTION_INPUT_CHARS);
        String redacted = redactor.redact(bounded);
        return redacted.length() <= MAX_COMMENT_CHARS ? redacted : redacted.substring(0, MAX_COMMENT_CHARS);
    }
}
