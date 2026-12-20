package com.example.ragchat.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class ChunkerTest {

    @Test
    void headingTrailBecomesSectionPath() {
        Chunker chunker = new Chunker(100, 10);
        List<Chunk> chunks = chunker.chunk("# Auto\n\n## Collision\nPays for crashes.\n\n## Rental\nPays for rentals.", "Doc");

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).sectionPath()).isEqualTo("Auto > Collision");
        assertThat(chunks.get(0).text()).isEqualTo("Pays for crashes.");
        assertThat(chunks.get(1).sectionPath()).isEqualTo("Auto > Rental");
        assertThat(chunks.get(1).ordinal()).isEqualTo(1);
    }

    @Test
    void longSectionSplitsWithOverlap() {
        StringBuilder body = new StringBuilder("## Long\n");
        for (int i = 0; i < 40; i++) {
            body.append("Sentence number ").append(i).append(" has exactly eight little words here. ");
        }
        Chunker chunker = new Chunker(60, 12);

        List<Chunk> chunks = chunker.chunk(body.toString(), "Doc");

        assertThat(chunks.size()).isGreaterThan(3);
        for (int i = 1; i < chunks.size(); i++) {
            String[] prevWords = chunks.get(i - 1).text().split("\\s+");
            String expectedOverlap = String.join(" ", Arrays.copyOfRange(prevWords, prevWords.length - 12, prevWords.length));
            assertThat(chunks.get(i).text()).startsWith(expectedOverlap);
        }
        // no chunk balloons far past the target (target + overlap + one sentence of slack)
        assertThat(chunks).allSatisfy(c -> assertThat(c.text().split("\\s+").length).isLessThanOrEqualTo(60 + 12 + 10));
    }

    @Test
    void emptySectionsProduceNoChunks() {
        assertThat(new Chunker(100, 10).chunk("# Title\n\n## Empty\n\n## Also empty\n", "Doc")).isEmpty();
    }

    @Test
    void overlapMustBeSmallerThanTarget() {
        assertThatThrownBy(() -> new Chunker(20, 20)).isInstanceOf(IllegalArgumentException.class);
    }
}
