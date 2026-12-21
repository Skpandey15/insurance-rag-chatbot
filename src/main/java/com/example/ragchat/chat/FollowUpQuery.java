package com.example.ragchat.chat;

import com.example.ragchat.llm.Turn;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Turns a short follow-up question into a search query.
 *
 * <p>The old rule always glued the previous question in front of any short follow-up. That is right for "How long does it
 * take?" (it only makes sense with the earlier question), but wrong for "What about rental cars?" after a question about
 * collision deductibles: the old words dominate and the new topic is lost, so retrieval returned the wrong sections
 * (found in the live Claude run on 2026-12-20).
 *
 * <p>The rule now asks one question: <b>does the follow-up bring a topic of its own?</b>
 * <ul>
 *   <li>It points back with a pronoun ("it", "that", "its", "those") -> it depends on the earlier question: borrow it.
 *   <li>It has no topic word left after removing filler, state/product names and generic words ("What about in Texas?",
 *       "What about for renters?", "What about the deductible?") -> the topic carries over: borrow it.
 *   <li>Otherwise ("What about rental cars?", "And roadside help?") -> it is a new topic: search for it alone, and
 *       let ChatService take a second look with the earlier question borrowed ({@link #borrowedAlternative}).
 * </ul>
 * A state or product named in the follow-up still narrows the search; see {@link QuestionScope}.
 *
 * <p>This is a heuristic. The second look softens its main weakness (a follow-up that names a topic <i>and</i> also
 * depends on the earlier one), but does not remove it. The planned upgrade is to let a small LLM rewrite the question into a
 * standalone one, with this rule as the fallback when the model is unavailable.
 */
final class FollowUpQuery {

    /** A question longer than this is assumed to stand on its own. */
    private static final int MAX_FOLLOW_UP_WORDS = 8;

    /** Words that point back at something said earlier. */
    private static final Set<String> REFERENTS = Set.of("it", "its", "that", "this", "they", "them", "those", "these", "one", "ones", "same");

    /** Question filler and very common words. They never carry a topic. */
    private static final Set<String> FILLER = Set.of(
            "a", "an", "the", "and", "or", "but", "also", "too", "so", "what", "whats", "which", "who", "how", "when", "where", "why",
            "is", "are", "was", "were", "be", "been", "am", "do", "does", "did", "can", "could", "would", "should", "will", "shall",
            "may", "might", "must", "i", "me", "my", "mine", "we", "our", "you", "your", "there", "any", "some", "for", "in", "on",
            "at", "of", "to", "from", "with", "about", "as", "if", "then", "than", "by", "up", "out", "get", "got", "have", "has", "had",
            "need", "want", "know", "tell", "show", "please", "ok", "okay", "yes", "no", "s", "t", "ll", "re", "ve", "d", "m",
            "long", "much", "many", "often", "soon",
            "cover", "covers", "covered", "covering", "coverage", "insurance", "policy");

    /** Names a state or a product. They narrow the search (QuestionScope) but are not a topic. */
    private static final Set<String> SCOPE = Set.of(
            "texas", "california", "tx", "ca", "renters", "renter", "homeowners", "homeowner", "home", "house", "auto", "automobile");

    /** Aspects of some subject ("the deductible"). On their own they need the earlier subject. */
    private static final Set<String> ASPECTS = Set.of(
            "deductible", "deductibles", "premium", "premiums", "limit", "limits", "cost", "costs", "price", "prices",
            "rate", "rates", "fee", "fees");

    private FollowUpQuery() {}

    static String build(String question, List<Turn> history) {
        return build(question, history, null);
    }

    /**
     * @param pinnedSubject the latest question of this conversation that stood on its own, kept by the session even after
     *                      it has left the history window (null when there is none, e.g. a session stored before this existed)
     */
    static String build(String question, List<Turn> history, String pinnedSubject) {
        if (question.split("\\s+").length > MAX_FOLLOW_UP_WORDS || (isEmpty(history) && isBlank(pinnedSubject))) {
            return question;
        }
        if (!bringsOwnTopic(question)) {
            return subject(history, pinnedSubject).map(earlier -> earlier + " " + question).orElse(question);
        }
        return question;
    }

    /**
     * The earlier user message a follow-up should borrow: the latest one that can stand on its own. A chain such as
     * "collision deductibles?" -> "what is its range?" -> "how long does it take?" must borrow the first question, not
     * the second (which is only a pointer). If nothing in the window stands alone, the session's pinned subject is used (it
     * outlives the window: after more than a window's worth of pointers the original question is gone from the history, which
     * is what made a long run of "what about it?" lose the topic). With neither, the latest user message is used, as before.
     */
    private static Optional<String> subject(List<Turn> history, String pinnedSubject) {
        String latest = null;
        for (int i = (history == null ? 0 : history.size()) - 1; i >= 0; i--) {
            Turn t = history.get(i);
            if (!"user".equals(t.role())) {
                continue;
            }
            if (latest == null) {
                latest = t.content();
            }
            if (standsAlone(t.content())) {
                return Optional.of(t.content());
            }
        }
        return isBlank(pinnedSubject) ? Optional.ofNullable(latest) : Optional.of(pinnedSubject);
    }

    private static boolean isEmpty(List<Turn> history) {
        return history == null || history.isEmpty();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /** True when a question can serve as the conversation's subject: long enough, or it names a topic of its own. */
    static boolean standsAlone(String question) {
        return question.split("\\s+").length > MAX_FOLLOW_UP_WORDS || bringsOwnTopic(question);
    }

    /**
     * For a short follow-up that {@link #build} searches ON ITS OWN, the same question with the previous one borrowed.
     * ChatService uses it as a second look: the topic alone can be too thin to pass the answer gate ("What about
     * delivery?"), and the earlier question may supply sources the follow-up needs ("What about my belongings?").
     * Empty when there is nothing to borrow, the question is long, or {@link #build} already borrowed.
     */
    static Optional<String> borrowedAlternative(String question, List<Turn> history) {
        return borrowedAlternative(question, history, null);
    }

    static Optional<String> borrowedAlternative(String question, List<Turn> history, String pinnedSubject) {
        if ((isEmpty(history) && isBlank(pinnedSubject)) || question.split("\\s+").length > MAX_FOLLOW_UP_WORDS || !bringsOwnTopic(question)) {
            return Optional.empty();
        }
        return subject(history, pinnedSubject).map(earlier -> earlier + " " + question);
    }

    /** True when the question names a topic of its own and does not point back at an earlier answer. */
    static boolean bringsOwnTopic(String question) {
        String[] words = Arrays.stream(question.toLowerCase().split("[^a-z0-9]+")).filter(w -> !w.isEmpty()).toArray(String[]::new);
        boolean ownTopicWord = false;
        for (String w : words) {
            if (REFERENTS.contains(w)) {
                return false; // "it", "that", ...: depends on what was said before
            }
            if (!FILLER.contains(w) && !SCOPE.contains(w) && !ASPECTS.contains(w)) {
                ownTopicWord = true;
            }
        }
        return ownTopicWord;
    }
}
