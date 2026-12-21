package com.example.ragchat.chat;

import java.util.List;

/**
 * Final payload of a chat turn (the last SSE event, or the whole body of /v1/chat/sync).
 *
 * @param degraded   true when the answer came from search mode instead of generation
 * @param grounded   true when the answer cites at least one valid source (or is an explicit "I don't know").
 *                   The UI warns when false.
 * @param confidence best vector similarity of the retrieved sources (0..1), a retrieval-quality signal
 * @param stored     false when this turn could not be written to the conversation store or the conversation log. The answer
 *                   itself is complete and correct, but a follow-up question may not remember it, and feedback on it may not
 *                   be recorded. The UI tells the customer. See {@code ChatService} for why the answer is not withheld instead.
 */
public record ChatResult(
        String conversationId,
        String messageId,
        String answer,
        List<Citation> citations,
        boolean handoff,
        boolean degraded,
        boolean grounded,
        double confidence,
        String decision,
        String model,
        long latencyMs,
        long inputTokens,
        long outputTokens,
        boolean stored) {

    /** A result whose turn was stored (the normal case). */
    public ChatResult(
            String conversationId, String messageId, String answer, List<Citation> citations, boolean handoff, boolean degraded,
            boolean grounded, double confidence, String decision, String model, long latencyMs, long inputTokens,
            long outputTokens) {
        this(conversationId, messageId, answer, citations, handoff, degraded, grounded, confidence, decision, model, latencyMs,
                inputTokens, outputTokens, true);
    }

    /** The same result, marked as not stored. */
    public ChatResult notStored() {
        return new ChatResult(conversationId, messageId, answer, citations, handoff, degraded, grounded, confidence, decision,
                model, latencyMs, inputTokens, outputTokens, false);
    }
}
