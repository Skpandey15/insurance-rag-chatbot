package com.example.ragchat.guard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Dates of birth and street addresses. The patterns are deliberately narrow: this runs on every question before the model sees
 * it, so wrongly blanking an ordinary question costs more than missing an unusual address. Names are NOT covered (they need an
 * NER model); the last test in this class records that so nobody assumes otherwise.
 */
class PiiRedactorDobAddressTest {

    private final PiiRedactor redactor = new PiiRedactor();

    @ParameterizedTest
    @ValueSource(strings = {
            "my date of birth is 03/04/1985",
            "DOB: 1985-03-04",
            "I was born on March 4, 1985",
            "born 4 March 1985",
            "Born on 4th of March, 1985",
            "d.o.b. 3-4-85",
            "her birthday is Mar. 4th 1985",
            "DOB (03/04/1985)",
            "birthdate: 4.3.1985",
            "my birthday is on March 4, 1985",
            "my date of birth was on 03/04/1985",
            "birthday falls on March 4, 1985",
            "date of birth is the 4th of March 1985",
    })
    void aDateAfterABirthWordIsRedacted(String text) {
        String out = redactor.redact(text);
        assertThat(out).contains("[DOB]");
        assertThat(out).doesNotContain("1985").doesNotContain("-85");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "I live at 123 Main Street, Springfield, IL 62704 and want a quote",
            "my address is 4500 N. Oak Ave Apt 12",
            "221B Baker Street",
            "12 maple lane",
            "send it to 7 Elm St.",
            "we are at 9100 Ranch Road 620 North",
            "1600 Pennsylvania Avenue, Washington, DC 20500",
            "P.O. Box 4567",
            "PO Box 12",
    })
    void aStreetAddressOrPoBoxIsRedacted(String text) {
        String out = redactor.redact(text);
        assertThat(out).contains("[ADDRESS]");
        assertThat(out).doesNotContain("Main Street").doesNotContain("Oak Ave").doesNotContain("Baker").doesNotContain("maple")
                .doesNotContain("Elm").doesNotContain("Pennsylvania").doesNotContain("4567");
    }

    @Test
    void theRestOfTheSentenceSurvivesSoTheQuestionCanStillBeAnswered() {
        assertThat(redactor.redact("I live at 12 Oak St, Austin, TX 78701. Do I need flood coverage?"))
                .isEqualTo("I live at [ADDRESS]. Do I need flood coverage?");
        assertThat(redactor.redact("my date of birth is 03/04/1985, can I add a teen driver?"))
                .isEqualTo("my date of birth is [DOB], can I add a teen driver?");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "I live at 12 Oak Street Apt #12, Austin, TX 78701. Is flood covered? | I live at [ADDRESS]. Is flood covered?",
            "12 Oak Street, Unit #4 | [ADDRESS]",
            "12 Oak Street Apt 4B | [ADDRESS]",
            "12 Oak Street, Suite 100 | [ADDRESS]",
            "12 Oak Street Unit B | [ADDRESS]",
            "12 Oak Street, unit price rose | [ADDRESS], unit price rose",
            "12 Oak Street, aptitude test | [ADDRESS], aptitude test",
    })
    void theUnitAfterAStreetIsRedactedWithItAndOrdinaryWordsAreNot(String text, String expected) {
        assertThat(redactor.redact(text)).isEqualTo(expected);
    }

    @Test
    void severalKindsInOneMessageAreAllRedacted() {
        String out = redactor.redact("SSN 123-45-6789, DOB 03/04/1985, lives at 12 Oak St, phone (555) 123-4567");
        assertThat(out).contains("[SSN]", "[DOB]", "[ADDRESS]", "[PHONE]");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "the policy period starts March 1, 2025",
            "the effective date is 01/01/2025",
            "claims filed after 2024-03-15 are covered",
            "A driver born after 2005 may be a youthful driver",
            "you need their name, date of birth and license number",
            "within 30 days of the Court order",
            "for 2 drivers on the Policy Way",
            "up to 5 vehicles on the same policy",
            "after 12 months in the Home Drive plan",
            "limit of 100 dollars per Place",
            "I have 3 cars and 2 drivers in Texas",
            "Does my policy cover a tree falling on my house on Maple Street?",
            "Do you insure homes on 5th Avenue?",
            "Is $1,000 the deductible for hail?",
    })
    void ordinaryInsuranceTextIsLeftAlone(String text) {
        assertThat(redactor.redact(text)).isEqualTo(text);
    }

    @Test
    void nothingInTheQuestionSetsOrTheDocumentsIsMistakenForADobOrAnAddress() throws IOException {
        List<Path> files;
        try (Stream<Path> docs = Files.list(Path.of("data", "docs"))) {
            files = Stream.concat(
                    Stream.of(Path.of("eval", "golden.tsv"), Path.of("eval", "holdout.tsv"), Path.of("eval", "followups.tsv")),
                    docs.filter(p -> p.toString().endsWith(".md"))).toList();
        }
        int lines = 0;
        for (Path file : files) {
            for (String line : Files.readAllLines(file)) {
                if (line.startsWith("#") || line.isBlank()) {
                    continue;
                }
                lines++;
                String out = redactor.redact(line);
                assertThat(out).as(file + ": " + line).doesNotContain("[DOB]").doesNotContain("[ADDRESS]");
            }
        }
        assertThat(lines).as("the question sets and documents were found and read").isGreaterThan(300);
    }

    @Test
    void longOrAwkwardInputDoesNotTakeLong() {
        String manyWords = "1 " + "a ".repeat(20_000);
        String manyNumbers = "12345 ".repeat(5_000) + "St";
        String manyDashes = "born " + "3-".repeat(10_000);
        String longToken = "12 " + "a".repeat(20_000) + " St";
        for (String s : List.of(manyWords, manyNumbers, manyDashes, longToken)) {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> redactor.redact(s));
        }
    }

    @Test
    void peoplesNamesAreNotRedactedYet() {
        // Recorded on purpose: regexes cannot find names. Covering them needs an NER model (a new dependency or download).
        assertThat(redactor.redact("my name is Jane Doe and my husband is John Doe")).contains("Jane Doe", "John Doe");
    }
}
