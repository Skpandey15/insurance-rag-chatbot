package com.example.ragchat.chat;

import java.util.List;

/**
 * Final payload of a chat turn (the last SSE event, or the whole body of /v1/chat/sync).
 *
 * @param degraded   true when the answer came from search mode instead of generation
 * @param grounded   true when the answer cites at least one valid source (or is an explicit "I don't know").
 *                   The UI warns when false.
 * @param confidence best vector similarity of the retrieved sources (0..1), a retrieval-quality signal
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
        long outputTokens) {}
