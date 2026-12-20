package com.example.ragchat.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.store.RetrievedChunk;
import java.util.List;
import org.junit.jupiter.api.Test;

class RankFusionTest {

    private static RetrievedChunk chunk(long id) {
        return new RetrievedChunk(id, "doc" + id, "t", "s", "text", "auto", "CA", 0.5, 0);
    }

    @Test
    void chunkFoundByBothRetrieversBeatsChunksFoundByOne() {
        List<RetrievedChunk> vector = List.of(chunk(1), chunk(2), chunk(3));
        List<RetrievedChunk> keyword = List.of(chunk(9), chunk(2));

        List<RetrievedChunk> fused = RankFusion.rrf(List.of(vector, keyword), 60);

        assertThat(fused.get(0).chunkId()).isEqualTo(2L); // appears in both lists
        assertThat(fused).extracting(RetrievedChunk::chunkId).containsExactlyInAnyOrder(1L, 2L, 3L, 9L);
    }

    @Test
    void scoreMatchesTheFormula() {
        List<RetrievedChunk> fused = RankFusion.rrf(List.of(List.of(chunk(1)), List.of(chunk(1))), 60);
        assertThat(fused.get(0).rrfScore()).isEqualTo(2.0 / 61, org.assertj.core.data.Offset.offset(1e-12));
    }

    @Test
    void emptyInputsGiveEmptyOutput() {
        assertThat(RankFusion.rrf(List.of(List.of(), List.of()), 60)).isEmpty();
    }
}
