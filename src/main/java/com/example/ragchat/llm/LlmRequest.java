package com.example.ragchat.llm;

import com.example.ragchat.store.RetrievedChunk;
import java.util.List;

/**
 * @param userMessage the fully built final user turn (sources + question)
 * @param sources     the retrieved chunks, in the same order as the [n] numbers inside {@code userMessage};
 *                    generation clients ignore this, the search-mode client renders it directly
 */
public record LlmRequest(String systemPrompt, List<Turn> history, String userMessage, List<RetrievedChunk> sources) {}
