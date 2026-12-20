package com.example.ragchat.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.store.RetrievedChunk;
import java.util.List;
import org.junit.jupiter.api.Test;

class LexicalCoverageTest {

    private static RetrievedChunk chunk(String section, String text) {
        return new RetrievedChunk(1, "doc", "t", section, text, "auto", "CA", 0.5, 0);
    }

    @Test
    void inflectionsLineUp() {
        assertThat(LexicalCoverage.stem("vehicles")).isEqualTo(LexicalCoverage.stem("vehicle"));
        assertThat(LexicalCoverage.stem("damaged")).isEqualTo(LexicalCoverage.stem("damages"));
        assertThat(LexicalCoverage.stem("contacts")).isEqualTo(LexicalCoverage.stem("contacted"));
    }

    @Test
    void unknownSubjectHasLowCoverage() {
        List<RetrievedChunk> chunks = List.of(chunk("Auto > Exclusions", "Not covered: intentional damage and racing."));
        assertThat(LexicalCoverage.ratio("Do you insure motorcycles?", chunks)).isEqualTo(0.0);
    }

    @Test
    void knownSubjectHasHighCoverage() {
        List<RetrievedChunk> chunks = List.of(chunk("Auto > Comprehensive", "Hail damage to a vehicle is covered under comprehensive."));
        assertThat(LexicalCoverage.ratio("Is hail damage to my vehicle covered?", chunks)).isEqualTo(1.0);
    }

    @Test
    void questionWithNoDistinctiveWordsIsNeverPenalised() {
        assertThat(LexicalCoverage.ratio("What does my policy cover?", List.of(chunk("x", "y")))).isEqualTo(1.0);
    }

    @Test
    void aTranslatedWordCountsAsFoundWhenItsDocumentTermIsFound() {
        List<RetrievedChunk> chunks = List.of(chunk("Auto > Collision", "Collision coverage pays to repair your vehicle."));
        String question = "Someone rear-ended me, who pays?";
        double plain = LexicalCoverage.ratio(question, chunks);
        double translated = LexicalCoverage.ratio(question, chunks,
                java.util.Map.of("rear", java.util.Set.of("collision"), "ended", java.util.Set.of("collision")));
        assertThat(translated).isGreaterThan(plain);
    }

    @Test
    void aTranslationDoesNotExcuseOtherUnknownWords() {
        List<RetrievedChunk> chunks = List.of(chunk("Auto > Collision", "Collision coverage pays to repair your vehicle."));
        // 'rear-ended' is explained, but 'motorcycle' is not, so coverage must stay below 1.
        double ratio = LexicalCoverage.ratio("My motorcycle was rear-ended", chunks,
                java.util.Map.of("rear", java.util.Set.of("collision"), "ended", java.util.Set.of("collision")));
        assertThat(ratio).isLessThan(1.0);
    }
}
