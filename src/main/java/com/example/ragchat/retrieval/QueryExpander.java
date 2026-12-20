package com.example.ragchat.retrieval;

import com.example.ragchat.config.AppProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Bridges the vocabulary gap between how customers talk and how the documents are written.
 *
 * <p>Customers say "rear-ended", "fender bender", "money back", "ground shakes". The documents say "collision",
 * "refund", "earthquake". Embeddings close part of that gap, but not reliably, and the keyword search and the
 * key-term check in {@link LexicalCoverage} cannot see it at all. This class holds an editable thesaurus
 * ({@code data/lexicon.tsv}, one line per concept: lay phrases, a TAB, the document terms) and does two things:
 * <ol>
 *   <li>appends the document terms to the search query (vector and keyword), so the right passages are found;</li>
 *   <li>records which question words were "translated", so the key-term check treats a translated word as present
 *       when its document term is present.</li>
 * </ol>
 *
 * <p>The thesaurus only ever points at vocabulary the documents really use (a unit test enforces this). A phrase for
 * something the documents do not cover ("motorcycle", "pet") is deliberately NOT in it, so those questions still
 * end in a polite "I don't have that" instead of an invented answer.
 */
@Component
public class QueryExpander {

    private static final Logger log = LoggerFactory.getLogger(QueryExpander.class);
    private static final Pattern TOKEN = Pattern.compile("[a-z0-9]+");

    /**
     * @param addedTerms  document terms to append to the query, in order, without duplicates
     * @param equivalents question term (stemmed) -> document terms (stemmed) that count as the same idea
     */
    public record Expansion(List<String> addedTerms, Map<String, Set<String>> equivalents) {

        public static final Expansion NONE = new Expansion(List.of(), Map.of());

        public boolean isEmpty() {
            return addedTerms.isEmpty();
        }

        public String augment(String query) {
            return isEmpty() ? query : query + " " + String.join(" ", addedTerms);
        }
    }

    /** One lexicon line: any of the (stemmed) trigger phrases implies the document terms. */
    record Entry(List<List<String>> triggers, List<String> terms) {}

    private final List<Entry> entries;

    @Autowired
    public QueryExpander(AppProperties props) {
        this(load(props.lexiconFile()));
    }

    QueryExpander(List<Entry> entries) {
        this.entries = List.copyOf(entries);
    }

    public int entryCount() {
        return entries.size();
    }

    public Expansion expand(String query) {
        if (entries.isEmpty() || query == null || query.isBlank()) {
            return Expansion.NONE;
        }
        List<String> raw = tokens(query);
        List<String> stems = raw.stream().map(LexicalCoverage::stem).toList();
        Set<String> queryStems = new HashSet<>(stems);

        Set<String> added = new LinkedHashSet<>();
        Map<String, Set<String>> equivalents = new LinkedHashMap<>();

        for (Entry e : entries) {
            boolean fired = false;
            for (List<String> trigger : e.triggers()) {
                int at = indexOf(stems, trigger);
                if (at < 0) {
                    continue;
                }
                fired = true;
                // The words of EVERY matched phrase are now "explained" by the document terms
                // ("basement ... heavy rain" are two phrases of the same concept).
                for (int i = at; i < at + trigger.size(); i++) {
                    if (raw.get(i).length() >= 3) {
                        Set<String> eq = equivalents.computeIfAbsent(stems.get(i), k -> new LinkedHashSet<>());
                        e.terms().forEach(t -> eq.add(LexicalCoverage.stem(t)));
                    }
                }
            }
            if (fired) {
                for (String term : e.terms()) {
                    if (!queryStems.contains(LexicalCoverage.stem(term))) {
                        added.add(term);
                    }
                }
            }
        }
        return added.isEmpty() && equivalents.isEmpty()
                ? Expansion.NONE
                : new Expansion(List.copyOf(added), Map.copyOf(equivalents));
    }

    // ------------------------------------------------------------------ parsing

    private static List<Entry> load(String file) {
        if (file == null || file.isBlank()) {
            log.info("Query expansion disabled (app.lexicon-file is empty)");
            return List.of();
        }
        Path path = Path.of(file);
        if (!Files.isRegularFile(path)) {
            log.warn("Lexicon file {} not found: query expansion disabled", path.toAbsolutePath());
            return List.of();
        }
        try {
            List<Entry> parsed = parse(Files.readAllLines(path));
            log.info("Loaded {} lexicon entries from {}", parsed.size(), path);
            return parsed;
        } catch (IOException e) {
            log.warn("Could not read lexicon {}: {}. Query expansion disabled", path, e.getMessage());
            return List.of();
        }
    }

    static List<Entry> parse(List<String> lines) {
        List<Entry> out = new ArrayList<>();
        int lineNo = 0;
        for (String line : lines) {
            lineNo++;
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] cols = line.split("\t", -1);
            if (cols.length != 2 || cols[0].isBlank() || cols[1].isBlank()) {
                log.warn("Lexicon line {} ignored (need: phrases, TAB, terms): {}", lineNo, line);
                continue;
            }
            List<List<String>> triggers = new ArrayList<>();
            for (String phrase : cols[0].split(",")) {
                List<String> stems = tokens(phrase).stream().map(LexicalCoverage::stem).toList();
                if (!stems.isEmpty()) {
                    triggers.add(stems);
                }
            }
            List<String> terms = tokens(cols[1]);
            if (!triggers.isEmpty() && !terms.isEmpty()) {
                out.add(new Entry(List.copyOf(triggers), List.copyOf(terms)));
            }
        }
        return out;
    }

    public static List<String> tokens(String text) {
        List<String> out = new ArrayList<>();
        Matcher m = TOKEN.matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) {
            out.add(m.group());
        }
        return out;
    }

    /** Index of the first contiguous occurrence of {@code needle} in {@code haystack}, or -1. */
    private static int indexOf(List<String> haystack, List<String> needle) {
        for (int i = 0; i + needle.size() <= haystack.size(); i++) {
            if (haystack.subList(i, i + needle.size()).equals(needle)) {
                return i;
            }
        }
        return -1;
    }
}
