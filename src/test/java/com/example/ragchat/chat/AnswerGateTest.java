package com.example.ragchat.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.config.AppProperties;
import com.example.ragchat.retrieval.LexicalCoverage;
import com.example.ragchat.retrieval.RelevanceScorer;
import com.example.ragchat.retrieval.RetrievalResult;
import com.example.ragchat.store.RetrievedChunk;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class AnswerGateTest {

    /** Returns the same fixed score for every passage and counts how often it was asked. */
    static class FakeScorer implements RelevanceScorer {
        final boolean available;
        final double score;
        final boolean throwing;
        int calls;

        FakeScorer(boolean available, double score, boolean throwing) {
            this.available = available;
            this.score = score;
            this.throwing = throwing;
        }

        @Override public boolean isAvailable() { return available; }
        @Override public String modelName() { return "fake"; }
        @Override public List<Double> score(String q, List<String> passages) {
            calls++;
            if (throwing) {
                throw new IllegalStateException("boom");
            }
            List<Double> out = new ArrayList<>();
            passages.forEach(p -> out.add(score));
            return out;
        }
    }

    private static final AppProperties.Retrieval RETRIEVAL = new AppProperties.Retrieval(20, 5, 60, 0.30, 0.60, 0.50);
    private static final AppProperties.Relevance RELEVANCE = new AppProperties.Relevance("", 2.0, 0.34, -8.0);

    private static AnswerGate gate(FakeScorer s) {
        return new AnswerGate(new AppProperties(null, null, null, null, false, RETRIEVAL, RELEVANCE, null, null, null, null), s);
    }

    private static RetrievalResult result(double similarity) {
        RetrievedChunk c = new RetrievedChunk(1, "auto-ca", "Auto", "Auto > Collision", "Collision pays.", "auto", "CA", similarity, 0.03);
        return new RetrievalResult(List.of(c), similarity);
    }

    private static LexicalCoverage.Coverage cov(double ratio) {
        return new LexicalCoverage.Coverage(ratio, List.of(), 4);
    }

    @Test
    void belowTheFloorIsRejectedWithoutAskingTheModel() {
        FakeScorer s = new FakeScorer(true, 9, false);
        assertThat(gate(s).evaluate("q", result(0.29), cov(1.0)).answerable()).isFalse();
        assertThat(gate(s).evaluate("q", new RetrievalResult(List.of(), 0), cov(1.0)).answerable()).isFalse();
        assertThat(s.calls).isZero();
    }

    @Test
    void aStrongMatchIsAcceptedWithoutAskingTheModel() {
        FakeScorer s = new FakeScorer(true, -9, false);
        assertThat(gate(s).evaluate("q", result(0.60), cov(0.0)).answerable()).isTrue();
        assertThat(s.calls).isZero();
    }

    @Test
    void inTheGrayZoneAHighCrossEncoderScoreAcceptsEvenWithoutKeywords() {
        AnswerGate.Verdict v = gate(new FakeScorer(true, 2.0, false)).evaluate("q", result(0.45), cov(0.0));
        assertThat(v.answerable()).isTrue();
        assertThat(v.reason()).isEqualTo("cross-encoder-accept");
        assertThat(v.relevanceScore()).isEqualTo(2.0);
    }

    @Test
    void inTheGrayZoneKeywordsAndAMiddlingScoreTogetherAccept() {
        assertThat(gate(new FakeScorer(true, -3, false)).evaluate("q", result(0.45), cov(0.34)).answerable()).isTrue();
    }

    @Test
    void keywordsAloneAreNotEnoughWhenTheCrossEncoderSaysTheTextDoesNotAnswer() {
        // "how do I change a flat tire": every key word is in the roadside passage, but it does not answer
        AnswerGate.Verdict v = gate(new FakeScorer(true, -9, false)).evaluate("q", result(0.45), cov(1.0));
        assertThat(v.answerable()).isFalse();
        assertThat(v.reason()).isEqualTo("cross-encoder-reject");
    }

    @Test
    void aMiddlingScoreWithTooFewKeywordsRejects() {
        assertThat(gate(new FakeScorer(true, -3, false)).evaluate("q", result(0.45), cov(0.33)).answerable()).isFalse();
    }

    @Test
    void withoutACrossEncoderTheOriginalKeywordRuleApplies() {
        FakeScorer none = new FakeScorer(false, 0, false);
        assertThat(gate(none).evaluate("q", result(0.45), cov(0.50)).answerable()).isTrue();
        assertThat(gate(none).evaluate("q", result(0.45), cov(0.49)).answerable()).isFalse();
        assertThat(none.calls).isZero();
    }

    @Test
    void ifTheCrossEncoderThrowsTheKeywordRuleIsUsedInstead() {
        FakeScorer broken = new FakeScorer(true, 0, true);
        AnswerGate.Verdict v = gate(broken).evaluate("q", result(0.45), cov(0.50));
        assertThat(v.answerable()).isTrue();
        assertThat(v.reason()).isEqualTo("keywords-only");
        assertThat(broken.calls).isEqualTo(1);
    }
}
