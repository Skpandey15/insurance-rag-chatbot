package com.example.ragchat.retrieval;

import com.example.ragchat.store.RetrievedChunk;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reciprocal Rank Fusion: score(chunk) = sum over rankings of 1 / (k + rank).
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
                .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                .map(e -> byId.get(e.getKey()).withRrf(e.getValue()))
                .toList();
    }
}
