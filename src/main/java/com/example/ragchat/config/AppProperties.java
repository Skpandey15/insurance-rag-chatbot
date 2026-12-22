package com.example.ragchat.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * All tunables in one typed place.
 *
 * Values live in application.yml (override with APP_* env vars).
 *
 * <p>{@code adminToken}: if set, /v1/admin/** requires header X-Admin-Token with this value; if blank, those
 * endpoints accept loopback callers only.
 *
 * <p>{@code metricsToken}: a scraper's token. Sent as {@code Authorization: Bearer}, it may read /v1/admin/metrics
 * and nothing else; blank = no such token.
 */
@ConfigurationProperties(prefix = "app")
public record AppProperties(
        String docsDir,
        String evalFile,
        String lexiconFile,
        String adminToken,
        boolean ingestOnStartup,
        Retrieval retrieval,
        Relevance relevance,
        Chunking chunking,
        Chat chat,
        Llm llm,
        String metricsToken) {

    /**
     * @param minVectorSimilarity below this, nothing relevant exists: NO_ANSWER
     * @param strongSimilarity    at or above this we trust the match outright; between min and strong ("gray zone")
     *                            we also require the question's key terms to appear in the retrieved text
     * @param minTermCoverage     required share (0..1) of distinctive question terms found in the gray zone;
     *                            0 disables the check
     */
    public record Retrieval(
            int candidates, int topK, int rrfK, double minVectorSimilarity, double strongSimilarity, double minTermCoverage) {}

    /**
     * The cross-encoder step of the answer gate (see AnswerGate).
     *
     * @param modelDir    folder with model_quantized.onnx and tokenizer.json; empty or missing = key-word rule only
     * @param acceptScore a passage scoring at least this answers the question outright
     * @param minCoverage otherwise: share of key words that must be found in the passages ...
     * @param minScore    ... and the best passage must score at least this
     */
    public record Relevance(String modelDir, double acceptScore, double minCoverage, double minScore) {}

    public record Chunking(int targetWords, int overlapWords) {}

    public record Chat(int historyTurns, int sessionTtlMinutes, int maxQuestionChars) {}

    public record Llm(
            String provider,
            String model,
            String effort,
            int maxTokens,
            int timeoutSeconds,
            int breakerFailureThreshold,
            int breakerOpenSeconds) {}
}
