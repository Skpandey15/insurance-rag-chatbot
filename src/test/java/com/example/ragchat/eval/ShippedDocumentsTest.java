package com.example.ragchat.eval;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** The golden questions can only guard a document they ask about, so every shipped document needs one. */
class ShippedDocumentsTest {

    private static List<Path> documents() throws IOException {
        try (var files = Files.walk(Path.of("data/docs"))) {
            return files.filter(p -> p.toString().endsWith(".md")).sorted().toList();
        }
    }

    @Test
    void everyDocumentIsTheExpectedSourceOfAtLeastOneGoldenQuestion() throws IOException {
        Set<String> asked = Files.readAllLines(Path.of("eval/golden.tsv")).stream()
                .filter(l -> !l.startsWith("#") && !l.startsWith("id\t"))
                .map(l -> l.split("\t", -1))
                .filter(f -> f.length >= 5 && !(f.length > 5 && f[5].trim().equals("KNOWN_GAP")))
                .flatMap(f -> Arrays.stream(f[4].trim().split("\\s*,\\s*")))
                .collect(Collectors.toSet());

        assertThat(documents()).isNotEmpty().allSatisfy(document -> assertThat(asked)
                .contains(document.getFileName().toString().replace(".md", "")));
    }

    @Test
    void everyDocumentSaysWhichProductAndStateItIsFor() throws IOException {
        // Left out, the loader falls back to "all": a California document would then be quoted to everyone.
        for (Path document : documents()) {
            String frontMatter = Files.readString(document).split("\n---", 2)[0];
            assertThat(frontMatter).as(document.toString()).startsWith("---")
                    .contains("\ntitle: ", "\nproduct: ", "\nstate: ", "\neffective_date: ");
        }
    }
}
