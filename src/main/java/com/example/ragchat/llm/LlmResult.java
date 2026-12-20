package com.example.ragchat.llm;

/**
 * @param degraded true when the answer came from search mode (extractive) instead of generation
 * @param refused  true when the model declined to answer (safety refusal)
 */
public record LlmResult(
        String text, String model, long inputTokens, long outputTokens, boolean degraded, boolean refused) {

    public LlmResult asDegraded() {
        return new LlmResult(text, model, inputTokens, outputTokens, true, refused);
    }
}
