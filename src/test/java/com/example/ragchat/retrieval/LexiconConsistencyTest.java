package com.example.ragchat.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Guards the two editing rules of data/lexicon.tsv:
 * (1) every target word must be vocabulary the documents really use, otherwise the thesaurus would "translate" a
 *     customer's word into a word that retrieves nothing and silently does nothing (or worse, misleads);
 * (2) questions about things we do not insure must not trigger any translation.
 */
class LexiconConsistencyTest {

    private static final Path LEXICON = Path.of("data/lexicon.tsv");
    private static final Path DOCS = Path.of("data/docs");

    @Test
    void everyTargetWordAppearsInTheDocuments() throws IOException {
        Set<String> docWords = new HashSet<>();
        try (Stream<Path> files = Files.list(DOCS)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".md")).toList()) {
                QueryExpander.tokens(Files.readString(p)).forEach(w -> docWords.add(LexicalCoverage.stem(w)));
            }
        }
        List<QueryExpander.Entry> entries = QueryExpander.parse(Files.readAllLines(LEXICON));
        assertThat(entries).isNotEmpty();

        List<String> dead = entries.stream()
                .flatMap(e -> e.terms().stream())
                .filter(t -> !docWords.contains(LexicalCoverage.stem(t)))
                .distinct()
                .toList();
        assertThat(dead).as("lexicon target words that no document contains").isEmpty();
    }

    @Test
    void thingsWeDoNotInsureTriggerNoTranslation() throws IOException {
        QueryExpander expander = new QueryExpander(QueryExpander.parse(Files.readAllLines(LEXICON)));
        List<String> unsupported = List.of(
                "Do you insure motorcycles?",
                "Does pet insurance cover vet bills?",
                "Does Harborline sell life insurance?",
                "Can I insure my boat?",
                "Do you offer travel insurance for trips abroad?",
                "Is my business covered for employee injuries?",
                "Does your company offer health insurance for my family?",
                "Does my policy cover my tractor and farm equipment?",
                "Can I buy insurance for my drone?",
                "What is the capital of France?",
                "Who won the football game last night?");
        for (String q : unsupported) {
            assertThat(expander.expand(q).addedTerms()).as("terms added for: " + q).isEmpty();
        }
    }
}
