package com.example.ragchat.retrieval;

import com.example.ragchat.store.RetrievedChunk;
import java.util.List;

/**
 * @param chunks        the final top-k chunks, best first
 * @param topSimilarity best cosine similarity among the vector hits: our "do we actually have an answer?" signal
 * @param expansion     which customer words were translated into document terms (used by the key-term check)
 */
public record RetrievalResult(List<RetrievedChunk> chunks, double topSimilarity, QueryExpander.Expansion expansion) {

    public RetrievalResult(List<RetrievedChunk> chunks, double topSimilarity) {
        this(chunks, topSimilarity, QueryExpander.Expansion.NONE);
    }

    public boolean isEmpty() {
        return chunks.isEmpty();
    }
}
