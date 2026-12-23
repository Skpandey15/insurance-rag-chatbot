package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.ragchat.config.RetentionProperties;
import com.example.ragchat.guard.PiiRedactor;
import com.example.ragchat.ingest.Chunk;
import com.example.ragchat.store.ConversationRepository;
import com.example.ragchat.store.RetentionService;
import com.example.ragchat.store.ReviewRepository;
import com.example.ragchat.testdb.Fixtures;
import com.example.ragchat.testdb.RealDatabase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** The review queue on a real database, from a thumbs-down to the golden line. */
class ReviewQueueDatabaseTest {

    static RealDatabase db;
    static JdbcTemplate jdbc;

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @BeforeAll
    static void start() {
        db = RealDatabase.create();
        jdbc = db.jdbc();
    }

    @AfterAll
    static void stop() {
        if (db != null) {
            db.close();
        }
    }

    @BeforeEach
    void empty() {
        jdbc.execute("TRUNCATE feedback, messages, conversations, chunks, documents CASCADE");
    }

    private ReviewController controller() {
        return new ReviewController(new ReviewRepository(jdbc), db.chunks(), new PiiRedactor(),
                new RetentionProperties(2, 100, 60, 5), meters);
    }

    /** One stored turn about the indexed home document, rated by the customer. */
    private static void turn(String messageId, int rating, String comment) {
        ConversationRepository conversations = new ConversationRepository(jdbc);
        List<Chunk> chunks = Fixtures.oneChunk("Earthquake damage is excluded.");
        db.chunks().replaceDocument(Fixtures.document("home-ca", "home", "CA", "v1"), chunks, Fixtures.vectorsFor(chunks));
        long chunkId = jdbc.queryForObject("SELECT chunk_id FROM chunks", Long.class);
        conversations.ensureConversation("c-" + messageId, "CA", "home", null);
        conversations.saveMessage(messageId + "-q", "c-" + messageId, "user", "Is\tearthquake damage\ncovered?",
                null, "ANSWER", null, 0, 0, 0);
        conversations.saveMessage(messageId, "c-" + messageId, "assistant", "Yes it is.", List.of(chunkId), "ANSWER", "none", 0, 0, 1);
        conversations.saveFeedback(messageId, rating, comment);
    }

    @SuppressWarnings("unchecked")
    private List<ReviewRepository.Item> items() {
        return (List<ReviewRepository.Item>) controller().queue(20).get("items");
    }

    @Test
    void onlyThumbsDownAreQueuedAndOneAnswerIsOneEntry() {
        turn("m-up", 1, null);
        turn("m-down", -1, "that is wrong");
        new ConversationRepository(jdbc).saveFeedback("m-down", -1, "still wrong");

        assertThat(items()).singleElement().satisfies(item -> {
            assertThat(item.messageId()).isEqualTo("m-down");
            assertThat(item.ratings()).isEqualTo(2);
            assertThat(item.comments()).isEqualTo("that is wrong | still wrong");
            assertThat(item.question()).contains("earthquake damage");
            assertThat(item.answer()).isEqualTo("Yes it is.");
            assertThat(item.sources()).containsExactly("home-ca > Section");
        });
        assertThat(new ReviewRepository(jdbc).waiting().answers()).isEqualTo(1);
    }

    @Test
    void reviewingClosesItRecordsWhoAndGivesALineForTheGoldenSet() {
        turn("m-down-123456", -1, null);

        Map<String, Object> out = controller().review("m-down-123456",
                new ReviewController.ReviewRequest("wrong_answer", "it is excluded; call 415-555-0100", "home-ca"),
                "shared-token").getBody();

        assertThat(out).containsEntry("goldenLine", "R-m-down-1\tCA\thome\tIs earthquake damage covered?\thome-ca");
        assertThat(items()).isEmpty();
        assertThat(jdbc.queryForMap("SELECT outcome, reviewed_by, review_note FROM feedback"))
                .containsEntry("outcome", "wrong_answer").containsEntry("reviewed_by", "shared-token")
                .satisfies(row -> assertThat((String) row.get("review_note")).contains("[PHONE]").doesNotContain("555"));
        assertThat(controller().queue(20)).containsEntry("open", 0).containsEntry("reviewed", Map.of("wrong_answer", 1));
        assertThat(meters.counter("rag.reviews.closed", "outcome", "wrong_answer").count()).isEqualTo(1);
    }

    @Test
    void aSecondReviewOfTheSameAnswerIsRefused() {
        turn("m-down", -1, null);
        var request = new ReviewController.ReviewRequest("not_a_problem", null, null);
        controller().review("m-down", request, "a");

        assertThat(controller().review("m-down", request, "b").getStatusCode().value()).isEqualTo(404);
        assertThat(jdbc.queryForObject("SELECT reviewed_by FROM feedback", String.class)).isEqualTo("a");
    }

    @Test
    void anOutcomeOrExpectationThatMakesNoSenseChangesNothing() {
        turn("m-down", -1, null);

        assertThatThrownBy(() -> controller().review("m-down", new ReviewController.ReviewRequest("bad", null, null), "a"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> controller().review("m-down",
                new ReviewController.ReviewRequest("wrong_answer", null, "home-fl"), "a"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(items()).hasSize(1);
    }

    @Test
    void theQueueIsDeletedWithTheChatLog() {
        turn("m-down", -1, null);
        jdbc.update("UPDATE messages SET created_at = now() - interval '3 days'");

        new RetentionService(jdbc, new RetentionProperties(2, 100, 60, 5), db.transactions()).purgeOlderThan(2);

        assertThat(items()).isEmpty();
    }
}
