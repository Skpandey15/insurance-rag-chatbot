package com.example.ragchat.llm;

import com.example.ragchat.store.RetrievedChunk;
import java.util.List;

/**
 * @param userMessage      the fully built final user turn (sources + question)
 * @param sources          the retrieved chunks, in the same order as the [n] numbers inside {@code userMessage};
 *                         generation clients ignore this, the search-mode client renders it directly
 * @param beforeRemoteCall run once when the request is about to wait for a remote model (its queue, then the call). The
 *                         caller uses it to give up the admission slot: that slot limits CPU work, and waiting is not CPU work
 */
public record LlmRequest(
        String systemPrompt, List<Turn> history, String userMessage, List<RetrievedChunk> sources, Runnable beforeRemoteCall) {

    /** A request with nothing to do before the call. */
    public LlmRequest(String systemPrompt, List<Turn> history, String userMessage, List<RetrievedChunk> sources) {
        this(systemPrompt, history, userMessage, sources, () -> { });
    }
}
