package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.guard.PiiRedactor;
import com.example.ragchat.store.ConversationRepository;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class FeedbackControllerTest {

    /** Records what would have been written to the database. */
    private static final class RecordingRepository extends ConversationRepository {
        final List<String> comments = new ArrayList<>();

        RecordingRepository() {
            super(null);
        }

        @Override
        public void saveFeedback(String msgId, int rating, String comment) {
            comments.add(comment);
        }
    }

    private final RecordingRepository repository = new RecordingRepository();
    private final FeedbackController controller = new FeedbackController(repository, new PiiRedactor());

    private String stored(String comment) {
        var response = controller.feedback(new FeedbackController.FeedbackRequest("m1", -1, comment));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return repository.comments.get(repository.comments.size() - 1);
    }

    @Test
    void personalDetailsInACommentAreRedactedBeforeTheyAreStored() {
        String saved = stored("Call me on 555-123-4567 or jo@example.com, my SSN is 123-45-6789, policy AB-123456");

        assertThat(saved)
                .contains("[PHONE]", "[EMAIL]", "[SSN]", "[ID]")
                .doesNotContain("555-123-4567", "jo@example.com", "123-45-6789", "AB-123456");
    }

    @Test
    void anIdentifierAcrossTheLengthLimitIsRedactedNotLeftHalfCut() {
        // The raw SSN occupies characters 491-501, so cutting at 500 BEFORE redacting would store "123-45-678".
        // Redacted first, it becomes the 5-character "[SSN]" and fits.
        String saved = stored("a".repeat(489) + " 123-45-6789 and more words");

        assertThat(saved).contains("[SSN]").doesNotContain("123-4").doesNotContain("678");
        assertThat(saved.length()).isLessThanOrEqualTo(500);
    }

    @Test
    void aLongCommentIsCutToTheLimitAndAMissingOneStaysMissing() {
        assertThat(stored("x".repeat(2000))).hasSize(500);
        assertThat(stored(null)).isNull();
        assertThat(stored("Wrong state in the answer")).isEqualTo("Wrong state in the answer");
    }

    @Test
    void aBadRatingIsRefusedAndNothingIsStored() {
        var response = controller.feedback(new FeedbackController.FeedbackRequest("m1", 5, "hi"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(repository.comments).isEmpty();
    }
}
