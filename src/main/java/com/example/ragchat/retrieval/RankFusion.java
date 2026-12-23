package com.example.ragchat.retrieval;

import com.example.ragchat.store.RetrievedChunk;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reciprocal Rank Fusion: score(chunk) = sum over rankings of 1 / (k + rank).
 *
 * <p>Ties are common (rank 1 in one list and 2 in the other equals the reverse), and are broken by what the passage is, not
 * by its database id: higher similarity, then document. So indexing the same documents again cannot reorder an answer.
 *
 * <p>Why RRF: vector similarity and keyword scores live on different scales, so they can't be added directly.
 * RRF uses only the RANK in each list, needs no calibration, and rewards chunks that appear in several lists.
 */
public final class RankFusion {

    private RankFusion() {}

    public static List<RetrievedChunk> rrf(List<List<RetrievedChunk>> rankings, int k) {
        Map<Long, Double> scores = new HashMap<>();
        Map<Long, RetrievedChunk> byId = new HashMap<>();
        for (List<RetrievedChunk> ranking : rankings) {
            for (int i = 0; i < ranking.size(); i++) {
                RetrievedChunk c = ranking.get(i);
                scores.merge(c.chunkId(), 1.0 / (k + i + 1), Double::sum);
                byId.putIfAbsent(c.chunkId(), c);
            }
        }
        return scores.entrySet().stream()
                .map(e -> byId.get(e.getKey()).withRrf(e.getValue()))
                .sorted(Comparator.comparingDouble(RetrievedChunk::rrfScore)
                        .thenComparingDouble(RetrievedChunk::similarity).reversed()
                        .thenComparing(RetrievedChunk::docId)
                        .thenComparingLong(RetrievedChunk::chunkId))   // within one document: its own order
                .toList();
    }
}
