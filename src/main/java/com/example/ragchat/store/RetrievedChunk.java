package com.example.ragchat.store;

/**
 * A chunk returned by search.
 *
 * @param similarity cosine similarity to the query (1 = identical direction). Used as the confidence signal.
 * @param rrfScore   Reciprocal Rank Fusion score once vector and keyword rankings are combined
 */
public record RetrievedChunk(
        long chunkId,
        String docId,
        String title,
        String sectionPath,
        String text,
        String product,
        String state,
        double similarity,
        double rrfScore) {

    public RetrievedChunk withRrf(double score) {
        return new RetrievedChunk(chunkId, docId, title, sectionPath, text, product, state, similarity, score);
    }
}
