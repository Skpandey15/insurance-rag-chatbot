package com.example.ragchat.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.List;
import org.junit.jupiter.api.Test;

class SemanticRelevanceTest {

    @Test
    void splitsSentencesAndDropsFragments() {
        List<String> s = SemanticRelevance.sentences(
                "Collision coverage pays to repair your vehicle. Yes.\nA lower deductible means a higher premium. $500 or $1,000.");
        assertThat(s).containsExactly(
                "Collision coverage pays to repair your vehicle.",
                "A lower deductible means a higher premium.");
    }

    @Test
    void headingIsTheLastSegmentOfTheSectionPath() {
        assertThat(SemanticRelevance.heading("Discounts - All States > Driving discounts")).isEqualTo("Driving discounts");
        assertThat(SemanticRelevance.heading("Overview")).isEqualTo("Overview");
    }

    @Test
    void cosineIsScaleInvariantAndHandlesZeroVectors() {
        assertThat(SemanticRelevance.cosine(new float[] {1, 0}, new float[] {5, 0})).isCloseTo(1.0, within(1e-9));
        assertThat(SemanticRelevance.cosine(new float[] {1, 0}, new float[] {0, 3})).isCloseTo(0.0, within(1e-9));
        assertThat(SemanticRelevance.cosine(new float[] {0, 0}, new float[] {1, 1})).isEqualTo(0.0);
    }
}
