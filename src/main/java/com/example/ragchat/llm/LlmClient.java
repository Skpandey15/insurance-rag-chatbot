package com.example.ragchat.llm;

import java.util.function.Consumer;

/**
 * The only thing the rest of the app knows about "the LLM". Implementations: Claude (generation) and
 * extractive (search mode). A wrapper adds circuit breaking + fallback (design doc, section 6.2).
 */
public interface LlmClient {

    /**
     * Generates an answer, calling {@code onToken} with text as it arrives (streaming).
     *
     * @throws RuntimeException on transport/API failure
     */
    LlmResult generate(LlmRequest request, Consumer<String> onToken);

    /** Short label for logs and the stats endpoint. */
    String name();
}
