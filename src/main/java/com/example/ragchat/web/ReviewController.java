package com.example.ragchat.web;

import com.example.ragchat.config.RetentionProperties;
import com.example.ragchat.guard.PiiRedactor;
import com.example.ragchat.store.ChunkRepository;
import com.example.ragchat.store.ReviewRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The review queue for thumbs-down answers. A reviewer judges each one; a confirmed failure becomes a line for
 * {@code eval/golden.tsv}, which goes in through a pull request like any change and from then on guards every release.
 */
@RestController
@RequestMapping("/v1/admin/reviews")
public class ReviewController {

    public enum Outcome { WRONG_ANSWER, WRONG_REFUSAL, DOCUMENT_GAP, NOT_A_PROBLEM }

    /** {@code expected}: what the golden set should require, a document id or HANDOFF, QUOTE, INJECTION, NO_ANSWER. Optional. */
    public record ReviewRequest(String outcome, String note, String expected) {}

    private static final Set<String> NON_ANSWERS = Set.of("HANDOFF", "QUOTE", "INJECTION", "NO_ANSWER");
    private static final int MAX_NOTE_CHARS = 500;
    private static final int MAX_ITEMS = 100;

    private final ReviewRepository reviews;
    private final ChunkRepository chunks;
    private final PiiRedactor redactor;
    private final RetentionProperties retention;
    private final MeterRegistry meters;

    public ReviewController(ReviewRepository reviews, ChunkRepository chunks, PiiRedactor redactor, RetentionProperties retention,
            MeterRegistry meters) {
        this.reviews = reviews;
        this.chunks = chunks;
        this.redactor = redactor;
        this.retention = retention;
        this.meters = meters;
    }

    @GetMapping
    public Map<String, Object> queue(@RequestParam(defaultValue = "20") int limit) {
        ReviewRepository.Waiting waiting = reviews.waiting();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("open", waiting.answers());
        out.put("oldestAgeHours", Math.round(waiting.oldestSeconds() / 360) / 10.0);
        out.put("deletedWithTheChatLogAfterDays", retention.messageDays());
        out.put("reviewed", reviews.outcomes());
        out.put("items", reviews.open(Math.clamp(limit, 1, MAX_ITEMS)));
        return out;
    }

    @PutMapping("/{messageId}")
    public ResponseEntity<Map<String, Object>> review(@PathVariable String messageId, @RequestBody ReviewRequest req,
            @RequestAttribute(name = AdminAccess.ACTOR, required = false) String reviewer) {
        Outcome outcome = outcome(req.outcome());
        String expected = expected(req.expected());
        ReviewRepository.Item item = reviews.findOpen(messageId).orElse(null);
        String name = outcome.name().toLowerCase(Locale.ROOT);
        int closed = item == null ? 0 : reviews.close(messageId, name, note(req.note()), reviewer);
        if (closed == 0) {
            return ResponseEntity.status(404).body(Map.of("error", "no open review for this message"));
        }
        meters.counter("rag.reviews.closed", "outcome", name).increment();
        AdminAccess.detail("outcome " + name);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("messageId", messageId);
        out.put("outcome", name);
        out.put("ratingsClosed", closed);
        if (expected != null && item.question() != null) {
            out.put("goldenLine", goldenLine(item, expected));
        }
        return ResponseEntity.ok(out);
    }

    private static Outcome outcome(String value) {
        for (Outcome o : Outcome.values()) {
            if (o.name().equalsIgnoreCase(value == null ? "" : value.strip())) {
                return o;
            }
        }
        throw new IllegalArgumentException("outcome must be one of wrong_answer, wrong_refusal, document_gap, not_a_problem");
    }

    private String expected(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        Set<String> documents = chunks.activeDocIds();
        List<String> parts = List.of(value.strip().split("\\s*,\\s*"));
        boolean valid = parts.size() == 1 && NON_ANSWERS.contains(parts.get(0)) || documents.containsAll(parts);
        if (!valid) {
            throw new IllegalArgumentException("expected must be HANDOFF, QUOTE, INJECTION, NO_ANSWER or indexed document ids");
        }
        return String.join(",", parts);
    }

    /** The note is free text about a customer's question: redacted like everything else that is stored. */
    private String note(String note) {
        if (note == null || note.isBlank()) {
            return null;
        }
        String redacted = redactor.redact(note.length() > 10 * MAX_NOTE_CHARS ? note.substring(0, 10 * MAX_NOTE_CHARS) : note);
        return redacted.length() > MAX_NOTE_CHARS ? redacted.substring(0, MAX_NOTE_CHARS) : redacted;
    }

    /** id, state, product, question, expect: the columns of eval/golden.tsv. The question is the stored, redacted one. */
    static String goldenLine(ReviewRepository.Item item, String expected) {
        return String.join("\t",
                "R-" + item.messageId().substring(0, Math.min(8, item.messageId().length())),
                item.state() == null ? "-" : item.state(),
                item.product() == null ? "-" : item.product(),
                item.question().replaceAll("\\s+", " ").strip(),
                expected);
    }
}
