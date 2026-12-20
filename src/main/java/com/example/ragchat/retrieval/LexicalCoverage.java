package com.example.ragchat.retrieval;

import com.example.ragchat.store.RetrievedChunk;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Do the retrieved passages even mention what the customer asked about?"
 *
 * <p>Embedding similarity measures TOPIC closeness: "Do you insure motorcycles?" is close to every auto passage
 * because both are about insurance, even though no passage mentions motorcycles. This check looks at the
 * question's distinctive words (after removing stop-words and words that appear in every insurance question) and
 * measures how many of them occur in the retrieved text.
 *
 * <p>It is a cheap, deterministic, explainable heuristic, not a replacement for a reranker or an LLM relevance
 * judgement. It is only applied in the "gray zone" of similarity (see ChatService), because a paraphrase such as
 * "fender bender" legitimately shares no words with "collision".
 */
public final class LexicalCoverage {

    private static final Pattern WORD = Pattern.compile("[A-Za-z]{3,}");

    private static final Set<String> IGNORED = Set.of(
            // stop-words
            "the", "and", "but", "for", "with", "from", "about", "are", "was", "were", "been", "does", "did", "has",
            "had", "have", "can", "could", "will", "would", "should", "may", "might", "must", "me", "my", "mine",
            "our", "you", "your", "its", "this", "that", "these", "those", "what", "which", "who", "whom", "whose",
            "when", "where", "why", "how", "there", "here", "not", "any", "some", "much", "many", "more", "most",
            "get", "got", "want", "need", "tell", "please", "also", "than", "then", "just", "into", "over", "under",
            "after", "before", "while", "long", "until", "like", "make", "made", "take", "give", "know", "happens",
            "happen", "thing", "things", "something", "anything", "someone", "other", "another", "both", "each",
            // words present in practically every question for this domain
            "insurance", "insure", "insured", "insurer", "policy", "policies", "coverage", "cover", "covers",
            "covered", "covering", "plan", "plans", "harborline", "mutual", "company", "customer", "offer", "offers",
            "sell", "sells", "include", "included", "includes",
            // present in nearly every passage, so finding them proves nothing ("damage to my bicycle")
            "damage", "damages", "damaged",
            // narrative filler: how people tell a story, not what they are asking about
            "help", "use", "used", "try", "say", "said", "look", "see", "seen", "go", "going", "went", "come", "came",
            "put", "run", "ran", "took", "taken", "hit", "keep", "kept", "let", "really", "very", "actually", "still",
            "already", "ever", "always", "never", "again", "since", "because", "during", "whether", "whatever",
            "way", "time", "times", "kind", "lot", "bit", "case", "okay", "yes", "today", "tonight", "yesterday",
            "tomorrow", "overnight", "night", "morning", "evening", "week", "month", "year", "day", "ago", "recently",
            "lately", "now", "currently", "soon", "yet");

    private LexicalCoverage() {}

    /** Share (0..1) of the question's distinctive terms found in the chunks. 1.0 if it has no distinctive terms. */
    public static double ratio(String question, List<RetrievedChunk> chunks) {
        return ratio(question, chunks, Map.of());
    }

    /**
     * Same, but a question word also counts as found when one of its {@code equivalents} (what the thesaurus says it
     * means in the documents' vocabulary, e.g. "rear-ended" -> "collision") is found.
     */
    public static double ratio(String question, List<RetrievedChunk> chunks, Map<String, Set<String>> equivalents) {
        return analyze(question, chunks, equivalents).ratio();
    }

    /** @param missing the question's distinctive words that neither they nor their translations were found for */
    public record Coverage(double ratio, List<String> missing, int terms) {}

    public static Coverage analyze(String question, List<RetrievedChunk> chunks, Map<String, Set<String>> equivalents) {
        Set<String> terms = contentTerms(question);
        if (terms.isEmpty()) {
            return new Coverage(1.0, List.of(), 0);
        }
        Set<String> available = new HashSet<>();
        for (RetrievedChunk c : chunks) {
            available.addAll(allTerms(c.sectionPath()));
            available.addAll(allTerms(c.text()));
        }
        List<String> missing = terms.stream()
                .filter(t -> !available.contains(t)
                        && equivalents.getOrDefault(t, Set.of()).stream().noneMatch(available::contains))
                .sorted()
                .toList();
        return new Coverage((double) (terms.size() - missing.size()) / terms.size(), missing, terms.size());
    }

    static Set<String> contentTerms(String text) {
        Set<String> out = new HashSet<>();
        Matcher m = WORD.matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) {
            String w = m.group();
            String s = stem(w);
            if (!IGNORED.contains(w) && !IGNORED.contains(s)) { // "gets" is as much a stop-word as "get"
                out.add(s);
            }
        }
        return out;
    }

    private static Set<String> allTerms(String text) {
        Set<String> out = new HashSet<>();
        Matcher m = WORD.matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) {
            out.add(stem(m.group()));
        }
        return out;
    }

    /** Deliberately crude suffix stripping, applied identically to both sides, so inflections line up. */
    static String stem(String w) {
        String s = w;
        if (s.length() > 4 && s.endsWith("ies")) {
            s = s.substring(0, s.length() - 3) + "y";
        } else if (s.length() > 4 && s.endsWith("s") && !s.endsWith("ss")) {
            s = s.substring(0, s.length() - 1);
        }
        for (String suffix : new String[] {"ing", "ed", "ly", "e"}) {
            if (s.length() - suffix.length() >= 4 && s.endsWith(suffix)) {
                s = s.substring(0, s.length() - suffix.length());
                break;
            }
        }
        return s;
    }
}
