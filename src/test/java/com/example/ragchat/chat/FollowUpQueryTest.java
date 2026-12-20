package com.example.ragchat.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.llm.Turn;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FollowUpQueryTest {

    private static final List<Turn> HISTORY = List.of(
            new Turn("user", "What deductible options do I have for collision coverage?"),
            new Turn("assistant", "In California you can choose $250, $500 or $1,000."));

    @ParameterizedTest(name = "own topic: \"{0}\"")
    @CsvSource(delimiter = '|', value = {
        "What about rental cars?",
        "And roadside help?",
        "What about earthquakes?",
        "What about autopay?",
        "Is hail covered?",
        "How is water damage handled?",
        "Are there exclusions I should know about?",
        "What about rental deductible?"
    })
    void followUpsThatNameANewTopicStandAlone(String question) {
        assertThat(FollowUpQuery.bringsOwnTopic(question)).isTrue();
        assertThat(FollowUpQuery.build(question, HISTORY)).isEqualTo(question);
    }

    @ParameterizedTest(name = "depends on the earlier question: \"{0}\"")
    @CsvSource(delimiter = '|', value = {
        "How long does it take?",
        "How can I add coverage for it?",
        "What is its deductible range?",
        "Is there a separate deductible for that?",
        "What about in Texas?",
        "What about for renters?",
        "What about the deductible?",
        "How much?",
        "And in CA?"
    })
    void followUpsThatOnlyMakeSenseWithThePreviousQuestionBorrowIt(String question) {
        assertThat(FollowUpQuery.bringsOwnTopic(question)).isFalse();
        assertThat(FollowUpQuery.build(question, HISTORY))
                .isEqualTo("What deductible options do I have for collision coverage? " + question);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Does my homeowners policy cover damage caused by a burst pipe in the upstairs bathroom?",
        "What is the wildfire coverage in California homeowners policies for older houses?"
    })
    void longQuestionsAreNeverTreatedAsFollowUps(String question) {
        assertThat(FollowUpQuery.build(question, HISTORY)).isEqualTo(question);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"How long does it take?", "What about rental cars?"})
    void withNoHistoryTheQuestionIsUnchanged(String question) {
        assertThat(FollowUpQuery.build(question, List.of())).isEqualTo(question);
    }

    @org.junit.jupiter.api.Test
    void usesTheMostRecentUserTurn() {
        List<Turn> two = List.of(
                new Turn("user", "Tell me about wildfire"), new Turn("assistant", "..."),
                new Turn("user", "Tell me about flood"), new Turn("assistant", "..."));
        assertThat(FollowUpQuery.build("How long does it last?", two)).isEqualTo("Tell me about flood How long does it last?");
    }

    @org.junit.jupiter.api.Test
    void aSecondLookIsOfferedOnlyForShortFollowUpsThatWereSearchedAlone() {
        // searched alone -> there is an alternative with the earlier question borrowed
        assertThat(FollowUpQuery.borrowedAlternative("What about delivery?", HISTORY))
                .contains("What deductible options do I have for collision coverage? What about delivery?");
        // already borrowed -> nothing more to try
        assertThat(FollowUpQuery.borrowedAlternative("How long does it take?", HISTORY)).isEmpty();
        // no history, or a long question -> nothing to borrow
        assertThat(FollowUpQuery.borrowedAlternative("What about delivery?", List.of())).isEmpty();
        assertThat(FollowUpQuery.borrowedAlternative("Does my homeowners policy cover damage caused by a burst pipe in the upstairs bathroom?", HISTORY)).isEmpty();
    }

    @org.junit.jupiter.api.Test
    void aChainOfPointersBorrowsTheOriginalQuestionNotThePreviousPointer() {
        // Found on the cluster 2026-12-20: asking "What is its deductible range?" twice made the second one borrow the first.
        List<Turn> chain = List.of(
                new Turn("user", "What deductible options do I have for collision coverage?"),
                new Turn("assistant", "You can choose $250, $500 or $1,000."),
                new Turn("user", "What is its deductible range?"),
                new Turn("assistant", "The same options apply."));
        assertThat(FollowUpQuery.build("How long does it take?", chain))
                .isEqualTo("What deductible options do I have for collision coverage? How long does it take?");
        assertThat(FollowUpQuery.borrowedAlternative("What about rental cars?", chain))
                .contains("What deductible options do I have for collision coverage? What about rental cars?");
    }

    @org.junit.jupiter.api.Test
    void aNewTopicInTheMiddleBecomesTheSubjectForLaterPointers() {
        List<Turn> switched = List.of(
                new Turn("user", "What deductible options do I have for collision coverage?"),
                new Turn("assistant", "You can choose $250, $500 or $1,000."),
                new Turn("user", "What about rental cars?"),
                new Turn("assistant", "It pays up to $40 a day."));
        assertThat(FollowUpQuery.build("How long does it last?", switched)).isEqualTo("What about rental cars? How long does it last?");
    }

    @org.junit.jupiter.api.Test
    void whenNothingEarlierStandsAloneTheLatestUserMessageIsStillBorrowed() {
        List<Turn> onlyPointers = List.of(
                new Turn("user", "What about it?"),
                new Turn("assistant", "Which one do you mean?"));
        assertThat(FollowUpQuery.build("How much?", onlyPointers)).isEqualTo("What about it? How much?");
    }
}
