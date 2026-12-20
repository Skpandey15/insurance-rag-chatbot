package com.example.ragchat.chat;

import com.example.ragchat.config.AppProperties;
import com.example.ragchat.retrieval.LexicalCoverage;
import com.example.ragchat.retrieval.RelevanceScorer;
import com.example.ragchat.retrieval.RetrievalResult;
import com.example.ragchat.store.RetrievedChunk;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * "Is there enough evidence to attempt an answer?" Decided WITHOUT the LLM, in three cheap-to-expensive steps:
 *
 * <ol>
 *   <li>Nothing similar was retrieved, or the best similarity is below the floor: NO. (No model call at all.)
 *   <li>The best similarity is at or above {@code strongSimilarity}: YES. (No model call at all.)
 *   <li>The gray zone between the two. Topic similarity alone cannot decide it ("do you insure motorcycles?" is close
 *       to every auto passage), so a cross-encoder reads the question together with each retrieved passage:
 *       YES if some passage scores at least {@code acceptScore}, or if the question's key words are mostly found in the
 *       passages ({@code minCoverage}) and the best score is not below {@code minScore}.
 * </ol>
 *
 * <p>If no cross-encoder is available (model files missing, or inference throws) step 3 falls back to the original
 * key-word rule, so the service keeps working with the previous behaviour.
 *
 * <p>The thresholds were fixed on the tuning sets and then validated once on a frozen holdout of 60 questions (see
 * README, Evaluation). Re-tune with a fresh holdout, never with that one.
 */
@Component
public class AnswerGate {

    private static final Logger log = LoggerFactory.getLogger(AnswerGate.class);

    /** @param relevanceScore best cross-encoder score, or NaN when the cross-encoder was not consulted */
    public record Verdict(boolean answerable, double relevanceScore, String reason) {}

    private final AppProperties.Retrieval retrieval;
    private final AppProperties.Relevance relevance;
    private final RelevanceScorer scorer;

    public AnswerGate(AppProperties props, RelevanceScorer scorer) {
        this.retrieval = props.retrieval();
        this.relevance = props.relevance();
        this.scorer = scorer;
    }

    /**
     * @param expandedQuery the question plus the thesaurus translation of the customer's wording; the cross-encoder
     *                      reads this version because it was measured to separate far better than the raw question
     */
    public Verdict evaluate(String expandedQuery, RetrievalResult result, LexicalCoverage.Coverage coverage) {
        if (result.isEmpty() || result.topSimilarity() < retrieval.minVectorSimilarity()) {
            return new Verdict(false, Double.NaN, "below-similarity-floor");
        }
        if (result.topSimilarity() >= retrieval.strongSimilarity()) {
            return new Verdict(true, Double.NaN, "strong-match");
        }
        if (scorer.isAvailable() && relevance != null) {
            try {
                double best = bestScore(expandedQuery, result.chunks());
                if (best >= relevance.acceptScore()) {
                    return new Verdict(true, best, "cross-encoder-accept");
                }
                boolean ok = coverage.ratio() >= relevance.minCoverage() && best >= relevance.minScore();
                return new Verdict(ok, best, ok ? "keywords-and-cross-encoder" : "cross-encoder-reject");
            } catch (RuntimeException e) {
                log.warn("Cross-encoder failed ({}); using the key-word rule for this request", e.toString());
            }
        }
        boolean ok = retrieval.minTermCoverage() <= 0 || coverage.ratio() >= retrieval.minTermCoverage();
        return new Verdict(ok, Double.NaN, ok ? "keywords-only" : "keywords-reject");
    }

    private double bestScore(String expandedQuery, List<RetrievedChunk> chunks) {
        // The section heading is part of what a passage says ("Roommates", "Flood"), so it is scored with the text.
        List<String> passages = chunks.stream().map(c -> c.sectionPath() + ". " + c.text()).toList();
        return scorer.score(expandedQuery, passages).stream().mapToDouble(Double::doubleValue).max().orElse(Double.NEGATIVE_INFINITY);
    }
}
