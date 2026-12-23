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

    private static RetrievedChunk chunk(long id, String doc, double similarity) {
        return new RetrievedChunk(id, doc, "t", "s", "text", "auto", "CA", similarity, 0);
    }

    @Test
    void equalScoresAreOrderedBySimilarityThenDocumentWhateverTheIds() {
        // Row ids are new after every re-index; the order of an answer's sources must not change with them.
        for (long[] ids : new long[][] {{1, 2, 3}, {300, 17, 4}, {5, 900, 64}}) {
            RetrievedChunk near = chunk(ids[0], "zebra", 0.9);
            RetrievedChunk first = chunk(ids[1], "apple", 0.5);
            RetrievedChunk second = chunk(ids[2], "mango", 0.5);

            List<RetrievedChunk> fused = RankFusion.rrf(List.of(List.of(second), List.of(near), List.of(first)), 60);

            assertThat(fused).extracting(RetrievedChunk::docId).containsExactly("zebra", "apple", "mango");
        }
    }

    @Test
    void emptyInputsGiveEmptyOutput() {
        assertThat(RankFusion.rrf(List.of(List.of(), List.of()), 60)).isEmpty();
    }
}
