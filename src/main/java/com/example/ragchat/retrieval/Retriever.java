package com.example.ragchat.retrieval;

import com.example.ragchat.config.AppProperties;
import com.example.ragchat.embed.Embedder;
import com.example.ragchat.store.ChunkRepository;
import com.example.ragchat.store.RetrievedChunk;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Hybrid retrieval (design doc, section 5.2): metadata filter -> vector search + keyword search -> RRF fusion.
 * A cross-encoder reranker is the planned next step (v1.1) and would slot in after fusion.
 */
@Component
public class Retriever {

    private static final Pattern TERM = Pattern.compile("[A-Za-z0-9]{3,}");

    private final Embedder embedder;
    private final ChunkRepository repo;
    private final AppProperties.Retrieval cfg;
    private final QueryExpander expander;

    public Retriever(Embedder embedder, ChunkRepository repo, AppProperties props, QueryExpander expander) {
        this.embedder = embedder;
        this.repo = repo;
        this.cfg = props.retrieval();
        this.expander = expander;
    }

    public RetrievalResult retrieve(String query, String state, String product) {
        QueryExpander.Expansion expansion = expander.expand(query);
        String searchText = expansion.augment(query); // customer wording + the documents' wording for it
        float[] q = embedder.embed(searchText);
        List<RetrievedChunk> byVector = repo.vectorSearch(q, state, product, cfg.candidates());
        List<RetrievedChunk> byKeyword = repo.keywordSearch(toOrTsQuery(searchText), q, state, product, cfg.candidates());

        List<RetrievedChunk> fused = RankFusion.rrf(List.of(byVector, byKeyword), cfg.rrfK());
        List<RetrievedChunk> top = fused.size() > cfg.topK() ? fused.subList(0, cfg.topK()) : fused;
        double topSimilarity = byVector.isEmpty() ? 0.0 : byVector.get(0).similarity();
        return new RetrievalResult(List.copyOf(top), topSimilarity, expansion);
    }

    /** "what does my plan cover" -> "what | does | plan | cover" (stop-words are dropped by Postgres). */
    static String toOrTsQuery(String question) {
        Set<String> terms = new LinkedHashSet<>();
        Matcher m = TERM.matcher(question);
        while (m.find()) {
            terms.add(m.group().toLowerCase());
        }
        return String.join(" | ", terms);
    }
}
