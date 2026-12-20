package com.example.ragchat.retrieval;

import com.example.ragchat.embed.Embedder;
import com.example.ragchat.store.ChunkRepository;
import com.example.ragchat.store.RetrievedChunk;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Sentence-level semantic evidence: "is there a SENTENCE in the retrieved passages that is about what the customer
 * asked?"
 *
 * <p>Chunk-level similarity is diluted: a 150-word chunk about collision coverage also mentions deductibles,
 * premiums and at-fault drivers, so almost any auto question looks "somewhat similar" to it. Comparing the question
 * with single sentences (and with the sentence plus its section heading) is much sharper. Sentence vectors are
 * cached by text, so after the first request this costs one embedding (the question) plus dot products.
 *
 * <p>This class only MEASURES. How the numbers become a decision is {@code RelevanceGate}.
 */
@Component
public class SemanticRelevance {

    private static final Pattern SENTENCE_END = Pattern.compile("(?<=[.!?])\\s+");
    private static final int MAX_CACHE = 20_000;

    /**
     * @param sentMax    best cosine between the question and any sentence of the retrieved chunks
     * @param sentMaxExp same, with the thesaurus words appended to the question
     * @param winMax     best over windows of two consecutive sentences
     * @param ctxMax     best over "section heading. sentence"
     * @param headMax    best over section headings alone
     * @param corpusMax  best sentence anywhere in the corpus, ignoring state/product filters
     * @param corpusMean mean cosine between the question and EVERY corpus sentence ("how insurance-like is it?")
     * @param corpusStd  standard deviation of the same
     */
    public record Signals(
            double sentMax, double sentMaxExp, double winMax, double ctxMax, double headMax,
            double corpusMax, double corpusMean, double corpusStd) {

        /** How far the best retrieved sentence stands out from the average sentence, in standard deviations. */
        public double z() {
            return corpusStd <= 1e-9 ? 0.0 : (sentMax - corpusMean) / corpusStd;
        }
    }

    private final Embedder embedder;
    private final ChunkRepository repo;
    private final Map<String, float[]> cache = new ConcurrentHashMap<>();

    public SemanticRelevance(Embedder embedder, ChunkRepository repo) {
        this.embedder = embedder;
        this.repo = repo;
    }

    public Signals analyze(String question, String expandedQuestion, List<RetrievedChunk> chunks) {
        float[] q = embedder.embed(question);
        float[] qExp = expandedQuestion.equals(question) ? q : embedder.embed(expandedQuestion);

        double sentMax = -1;
        double sentMaxExp = -1;
        double winMax = -1;
        double ctxMax = -1;
        double headMax = -1;
        for (RetrievedChunk c : chunks) {
            String heading = heading(c.sectionPath());
            headMax = Math.max(headMax, cosine(q, vec(heading)));
            List<String> sentences = sentences(c.text());
            for (int i = 0; i < sentences.size(); i++) {
                String s = sentences.get(i);
                sentMax = Math.max(sentMax, cosine(q, vec(s)));
                sentMaxExp = Math.max(sentMaxExp, cosine(qExp, vec(s)));
                ctxMax = Math.max(ctxMax, cosine(q, vec(heading + ". " + s)));
                if (i + 1 < sentences.size()) {
                    winMax = Math.max(winMax, cosine(q, vec(s + " " + sentences.get(i + 1))));
                }
            }
        }
        winMax = Math.max(winMax, sentMax); // a one-sentence chunk has no window

        double corpusMax = -1;
        double sum = 0;
        double sumSq = 0;
        int n = 0;
        for (RetrievedChunk c : repo.activeChunks()) {
            for (String s : sentences(c.text())) {
                double sim = cosine(q, vec(s));
                corpusMax = Math.max(corpusMax, sim);
                sum += sim;
                sumSq += sim * sim;
                n++;
            }
        }
        double mean = n == 0 ? 0 : sum / n;
        double std = n == 0 ? 0 : Math.sqrt(Math.max(0, sumSq / n - mean * mean));
        return new Signals(sentMax, sentMaxExp, winMax, ctxMax, headMax, corpusMax, mean, std);
    }

    // ------------------------------------------------------------------ helpers

    public static List<String> sentences(String text) {
        List<String> out = new ArrayList<>();
        for (String s : SENTENCE_END.split(text.replace('\n', ' ').strip())) {
            String t = s.strip();
            if (t.split("\\s+").length >= 4) {
                out.add(t);
            }
        }
        return out;
    }

    static String heading(String sectionPath) {
        int i = sectionPath.lastIndexOf(" > ");
        return i < 0 ? sectionPath : sectionPath.substring(i + 3);
    }

    private float[] vec(String text) {
        if (cache.size() > MAX_CACHE) {
            cache.clear();
        }
        return cache.computeIfAbsent(text, embedder::embed);
    }

    static double cosine(float[] a, float[] b) {
        double dot = 0;
        double na = 0;
        double nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        return na == 0 || nb == 0 ? 0 : dot / (Math.sqrt(na) * Math.sqrt(nb));
    }
}
