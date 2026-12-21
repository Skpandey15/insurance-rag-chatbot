package com.example.ragchat.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.llm.Turn;
import java.util.List;
import org.junit.jupiter.api.Test;

class ChatServiceHelpersTest {

    @Test
    void onlyCitationsThatPointAtRealSourcesCount() {
        assertThat(ChatService.citedNumbers("Yes [1][3]. Also [9] and [0].", 3)).containsExactly(1, 3);
        assertThat(ChatService.citedNumbers("No citations here.", 3)).isEmpty();
    }

    private static final List<Turn> COLLISION_TURN = List.of(
            new Turn("user", "What deductible options do I have for collision?"),
            new Turn("assistant", "You can choose $250, $500 or $1,000 [1]."));

    @Test
    void aFollowUpThatPointsBackBorrowsThePreviousQuestion() {
        assertThat(ChatService.buildSearchQuery("What is its deductible range?", COLLISION_TURN))
                .isEqualTo("What deductible options do I have for collision? What is its deductible range?");
    }

    @Test
    void aFollowUpWithItsOwnTopicIsSearchedAlone() {
        // This used to borrow the previous question, which buried "rental" under "deductible ... collision" (live run, 2026-12-20).
        assertThat(ChatService.buildSearchQuery("What about rental cars?", COLLISION_TURN)).isEqualTo("What about rental cars?");
    }

    @Test
    void withoutCitationMarkersCleansOnlyAssistantTurns() {
        List<Turn> cleaned = ChatService.withoutCitationMarkers(List.of(
                new Turn("user", "Is [1] a valid thing to type?"),
                new Turn("assistant", "Collision pays for repairs [1][2]. You choose a deductible at issue [4].")));
        assertThat(cleaned.get(0).content()).isEqualTo("Is [1] a valid thing to type?");
        assertThat(cleaned.get(1).content()).isEqualTo("Collision pays for repairs. You choose a deductible at issue.");
    }

    @Test
    void longOrFirstQuestionsAreLeftAlone() {
        assertThat(ChatService.buildSearchQuery("What about rental cars?", List.of())).isEqualTo("What about rental cars?");
        String longQuestion = "Does my homeowners policy cover damage caused by a burst pipe in the upstairs bathroom?";
        List<Turn> history = List.of(new Turn("user", "Hello there"), new Turn("assistant", "Hi"));
        assertThat(ChatService.buildSearchQuery(longQuestion, history)).isEqualTo(longQuestion);
    }

    private static com.example.ragchat.store.RetrievedChunk chunk(long id) {
        return new com.example.ragchat.store.RetrievedChunk(id, "doc", "Title", "Doc > S" + id, "text " + id, "auto", "CA", 0.5, 0.01);
    }

    private static com.example.ragchat.retrieval.RetrievalResult result(double topSimilarity, long... ids) {
        return new com.example.ragchat.retrieval.RetrievalResult(
                java.util.Arrays.stream(ids).mapToObj(ChatServiceHelpersTest::chunk).toList(), topSimilarity);
    }

    @Test
    void mergedSourcesKeepTheMainSearchsBestThreeThenFillFromTheOtherSearch() {
        var main = result(0.7, 1, 2, 3, 4, 5);
        var other = result(0.4, 9, 2, 8, 7, 6);
        var merged = ChatService.mergeSources(main, other);
        assertThat(merged.chunks()).extracting(c -> c.chunkId()).containsExactly(1L, 2L, 3L, 9L, 8L); // 2 is not repeated
        assertThat(merged.topSimilarity()).isEqualTo(0.7); // the main search's similarity decides, as before
    }

    @Test
    void mergedSourcesNeverGrowAndFallBackToTheMainSearchWhenTheOtherHasNothingNew() {
        var main = result(0.7, 1, 2, 3, 4, 5);
        assertThat(ChatService.mergeSources(main, result(0.2)).chunks()).extracting(c -> c.chunkId()).containsExactly(1L, 2L, 3L, 4L, 5L);
        assertThat(ChatService.mergeSources(result(0.7, 1, 2), result(0.2, 7, 8)).chunks()).hasSize(2);
    }

    @Test
    void onlyAServerIssuedConversationIdIsAccepted() {
        String fresh = ChatService.resolveConversationId(null);
        assertThat(fresh).matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
        assertThat(ChatService.resolveConversationId("  ")).isNotEqualTo(fresh);

        assertThat(ChatService.resolveConversationId("123E4567-E89B-12D3-A456-426614174000"))
                .isEqualTo("123e4567-e89b-12d3-a456-426614174000");   // one session per id, whatever the letter case

        for (String bad : new String[] {"test-1", "../../etc/passwd", "123e4567-e89b-12d3-a456-42661417400", "'; DROP TABLE messages;--", "a".repeat(5000)}) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> ChatService.resolveConversationId(bad))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void theSearchQueryBorrowsThePinnedSubjectWhenTheWindowHasLostIt() {
        List<Turn> pointersOnly = List.of(
                new Turn("user", "What is its deductible range?"),
                new Turn("assistant", "The same options apply [1]."));
        assertThat(ChatService.buildSearchQuery("How long does it take?", pointersOnly, "What deductible options do I have for collision?"))
                .isEqualTo("What deductible options do I have for collision? How long does it take?");
    }
}
