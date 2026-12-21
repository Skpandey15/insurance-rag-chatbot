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
    private static class RecordingRepository extends ConversationRepository {
        final List<String> comments = new ArrayList<>();
        java.util.Optional<OwnerRef> ownerOfMessage = java.util.Optional.empty();

        RecordingRepository() {
            super(null);
        }

        @Override
        public void saveFeedback(String msgId, int rating, String comment) {
            comments.add(comment);
        }

        @Override
        public java.util.Optional<OwnerRef> findOwnerOfMessage(String msgId) {
            return ownerOfMessage;
        }
    }

    private final RecordingRepository repository = new RecordingRepository();
    private final io.micrometer.core.instrument.simple.SimpleMeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
    private final FeedbackController controller =
            new FeedbackController(repository, new PiiRedactor(), new com.example.ragchat.chat.ChatMetrics(registry));

    private double rated(String rating) {
        var c = registry.find("rag.feedback").tag("rating", rating).counter();
        return c == null ? 0 : c.count();
    }

    private String stored(String comment) {
        var response = controller.feedback(new FeedbackController.FeedbackRequest("m1", -1, comment), null);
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
        var response = controller.feedback(new FeedbackController.FeedbackRequest("m1", 5, "hi"), null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(repository.comments).isEmpty();
    }

    // ---------------------------------------------------------------- signed-in callers rate only their own answers

    @Test
    void aSignedInCallerCanRateAnAnswerFromTheirOwnConversation() {
        repository.ownerOfMessage = java.util.Optional.of(new ConversationRepository.OwnerRef("alice"));
        var response = controller.feedback(new FeedbackController.FeedbackRequest("m1", 1, "good"), "alice");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(repository.comments).containsExactly("good");
    }

    @Test
    void aSignedInCallerCannotRateSomeoneElsesAnswerOrOneWithNoOwner() {
        repository.ownerOfMessage = java.util.Optional.of(new ConversationRepository.OwnerRef("alice"));
        assertThat(controller.feedback(new FeedbackController.FeedbackRequest("m1", 1, "x"), "mallory").getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        repository.ownerOfMessage = java.util.Optional.of(new ConversationRepository.OwnerRef(null));
        assertThat(controller.feedback(new FeedbackController.FeedbackRequest("m1", 1, "x"), "mallory").getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(repository.comments).isEmpty();
    }

    @Test
    void anUnknownMessageIsABadRequestNotAForbiddenOne() {
        repository.ownerOfMessage = java.util.Optional.empty();
        assertThat(controller.feedback(new FeedbackController.FeedbackRequest("nope", 1, "x"), "alice").getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(repository.comments).isEmpty();
    }

    @Test
    void aHugeCommentIsCutBeforeItReachesTheRedactorSoTheWorkStaysBounded() {
        java.util.concurrent.atomic.AtomicInteger handed = new java.util.concurrent.atomic.AtomicInteger();
        PiiRedactor spy = new PiiRedactor() {
            @Override
            public String redact(String text) {
                handed.set(text.length());
                return super.redact(text);
            }
        };
        var c = new FeedbackController(repository, spy, new com.example.ragchat.chat.ChatMetrics(registry));

        var res = c.feedback(new FeedbackController.FeedbackRequest("m1", -1, "born" + " ".repeat(3_000_000) + "x"), null);

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(handed.get()).as("characters given to the redactor").isEqualTo(5_000);
        assertThat(repository.comments.get(repository.comments.size() - 1)).hasSizeLessThanOrEqualTo(500);
    }

    @Test
    void aCommentThatShrinksTheMostWhenRedactedStillFillsTheKeptTextFromBeforeTheCut() {
        // An address is the biggest shrink (about 30 characters become "[ADDRESS]"). 5,000 characters of them still leave over 1,000
        // after redaction, so the 500 that are stored never reach the cut and no half-cut address can end up in them.
        String address = "1 Main St, Austin, TX 78701 ";
        String saved = stored(address.repeat(5_000 / address.length() + 50));
        assertThat(saved).hasSize(500).doesNotContain("Main").doesNotContain("78701").contains("[ADDRESS]");
    }

    @Test
    void storedRatingsAreCountedUpAndDown() {
        controller.feedback(new FeedbackController.FeedbackRequest("m1", 1, null), null);
        controller.feedback(new FeedbackController.FeedbackRequest("m2", -1, "wrong"), null);
        controller.feedback(new FeedbackController.FeedbackRequest("m3", -1, null), null);
        assertThat(rated("up")).isEqualTo(1);
        assertThat(rated("down")).isEqualTo(2);
    }

    @Test
    void aRefusedOrFailedRatingIsNotCounted() {
        controller.feedback(new FeedbackController.FeedbackRequest("m1", 5, null), null);      // bad rating: 400
        controller.feedback(new FeedbackController.FeedbackRequest(null, 1, null), null);      // no message id: 400
        var failing = new RecordingRepository() {
            @Override
            public void saveFeedback(String msgId, int rating, String comment) {
                throw new org.springframework.dao.DataIntegrityViolationException("no such message");
            }
        };
        var res = new FeedbackController(failing, new PiiRedactor(), new com.example.ragchat.chat.ChatMetrics(registry))
                .feedback(new FeedbackController.FeedbackRequest("gone", 1, null), null);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rated("up")).isZero();
        assertThat(rated("down")).isZero();
    }
}
