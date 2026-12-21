package com.example.ragchat.guard;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Runs the REAL name model. Skipped when the model is not downloaded (scripts/fetch-ner-model.sh), which is the case in CI today:
 * the required checks do not fetch it. Run locally after fetching the model. All names are invented.
 */
class OnnxNameTaggerModelTest {

    private static final String DIR = "models/xenova-bert-base-ner";
    private static OnnxNameTagger tagger;
    private static SimpleMeterRegistry meters;

    @BeforeAll
    static void load() {
        Assumptions.assumeTrue(Files.isRegularFile(Path.of(DIR, "model_quantized.onnx")), "name model not downloaded: run scripts/fetch-ner-model.sh");
        meters = new SimpleMeterRegistry();
        tagger = new OnnxNameTagger(DIR, 1, meters);
    }

    @AfterAll
    static void close() {
        if (tagger != null) {
            tagger.close();
        }
    }

    private static List<String> names(String text) {
        return tagger.personSpans(text).stream().map(s -> text.substring(s.start(), s.end())).toList();
    }

    private static double count(String meter) {
        var c = meters.find(meter).counter();
        return c == null ? -1 : c.count();
    }

    @Test
    void findsAFullNameInANormalSentence() {
        assertThat(names("My name is John Smith and I need to file a claim.")).containsExactly("John Smith");
    }

    @Test
    void findsSeveralPeople() {
        assertThat(names("Wei Chen was driving and Aisha Khan was the passenger.")).containsExactly("Wei Chen", "Aisha Khan");
    }

    @Test
    void findsANameTypedAllInLowerCaseAndReportsOffsetsInTheOriginalText() {
        String text = "my name is john smith and i want to cancel my policy";
        var spans = tagger.personSpans(text);
        assertThat(spans).hasSize(1);
        assertThat(text.substring(spans.get(0).start(), spans.get(0).end())).isEqualTo("john smith");
    }

    @Test
    void findsANameTypedInCapitals() {
        String text = "MY DAUGHTER MARIA GARCIA JUST GOT HER LICENSE";
        assertThat(names(text)).containsExactly("MARIA GARCIA");
    }

    @Test
    void findsANameWithAccentsAndAnApostrophe() {
        String text = "Please check whether José García's deductible applies.";
        var found = names(text);
        assertThat(found).hasSize(1);
        assertThat(found.get(0)).startsWith("José");
    }

    @Test
    void ordinaryInsuranceQuestionsHaveNoName() {
        for (String q : List.of("What is the deductible for collision coverage in California?", "Does Allstate cover hail damage in Colorado on a Tuesday?",
                "Is a pickup truck like the Chevrolet Silverado in a higher rating class?", "How does an Umbrella policy work with my Auto policy?")) {
            assertThat(names(q)).as(q).isEmpty();
        }
    }

    @Test
    void everySpanLiesInsideTheTextWhateverTheTextContains() {
        for (String text : List.of("😀 John Smith 😀 called 😀😀", "Zoë \u0000 Brown \t\n sent a note", "[CLS] John [SEP] Smith [PAD]", "a".repeat(3_000),
                "J.R.R. Tolkien and Dr. Seuss", "\u202e John Smith \u202c", "ＪＯＨＮ　ＳＭＩＴＨ", "x ".repeat(2_000) + "Mary Jones")) {
            for (var s : tagger.personSpans(text)) {
                assertThat(s.start()).as(text.substring(0, Math.min(20, text.length()))).isBetween(0, text.length() - 1);
                assertThat(s.end()).isBetween(s.start() + 1, text.length());
            }
        }
    }

    @Test
    void aNameInTheSecondWindowIsFoundWithCorrectOffsets() {
        String text = "The weather was fine and the road was dry. ".repeat(14) + "The other driver was Priya Patel, who stopped.";
        assertThat(text.length()).isGreaterThan(OnnxNameTagger.WINDOW_CHARS);
        var spans = tagger.personSpans(text);
        assertThat(spans).hasSize(1);
        assertThat(text.substring(spans.get(0).start(), spans.get(0).end())).isEqualTo("Priya Patel");
    }

    @Test
    void aHugeTextTakesBoundedTimeAndOnlyItsStartIsExamined() {
        String text = "The other driver was Tom Brown. ".repeat(200_000);           // about 6.4 million characters
        double before = count("rag.redaction.names.unexamined");
        long t0 = System.nanoTime();
        var spans = tagger.personSpans(text);
        long millis = (System.nanoTime() - t0) / 1_000_000;
        assertThat(millis).as("time for a 6.4 million character text").isLessThan(5_000);
        assertThat(spans).isNotEmpty();
        assertThat(spans).allSatisfy(s -> assertThat(s.end()).isLessThanOrEqualTo(OnnxNameTagger.MAX_TOTAL_CHARS));
        assertThat(count("rag.redaction.names.unexamined")).isEqualTo(before + 1);
    }

    @Test
    void blankAndNullTextAreHandled() {
        assertThat(tagger.personSpans(null)).isEmpty();
        assertThat(tagger.personSpans("")).isEmpty();
        assertThat(tagger.personSpans("   \n\t ")).isEmpty();
    }

    @Test
    void manyThreadsGetTheSameAnswersAsOne() throws Exception {
        List<String> texts = List.of("Call Maria Garcia about the claim.", "my name is john smith", "No person here at all.", "Wei Chen and Aisha Khan",
                "MY HUSBAND TOM BROWN DROVE");
        List<List<NameTagger.Span>> expected = texts.stream().map(tagger::personSpans).toList();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 400; i++) {
                final int k = i % texts.size();
                results.add(pool.submit(() -> tagger.personSpans(texts.get(k)).equals(expected.get(k))));
            }
            for (Future<Boolean> f : results) {
                assertThat(f.get()).isTrue();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void theCountersAndTheTimerMove() {
        double found = count("rag.redaction.names.found");
        long timed = meters.find("rag.redaction.names.time").timer().count();
        tagger.personSpans("Please call Robert Lee and Sofia Rossi.");
        assertThat(count("rag.redaction.names.found")).isEqualTo(found + 2);
        assertThat(meters.find("rag.redaction.names.time").timer().count()).isEqualTo(timed + 1);
    }

    @Test
    void aBrokenModelReturnsNoNamesCountsTheFailureAndDoesNotThrow() {
        SimpleMeterRegistry own = new SimpleMeterRegistry();
        OnnxNameTagger broken = new OnnxNameTagger(DIR, 1, own);
        broken.close();                                                          // the session is gone: every run now fails
        var result = broken.personSpans("My name is John Smith");
        assertThat(result).isEmpty();
        assertThat(own.find("rag.redaction.names.failures").counter().count()).isEqualTo(1.0);
        var redactor = new PiiRedactor(broken);
        assertThat(redactor.redact("John Smith, mail a@b.co")).isEqualTo("John Smith, mail [EMAIL]");
    }

    @Test
    void theWholePathRedactsNamesAndPatternsTogether() {
        var redactor = new PiiRedactor(tagger);
        String out = redactor.redact("Hi, I am Maria Garcia, born 03/04/1985, email maria@example.com, phone 555-123-4567. What does collision cover?");
        assertThat(out).doesNotContain("Maria", "Garcia", "1985", "maria@example.com", "555-123-4567");
        assertThat(out).contains("[NAME]", "[DOB]", "[EMAIL]", "[PHONE]", "What does collision cover?");
        assertThat(out.toLowerCase(Locale.ROOT)).doesNotContain("garcia");
    }
}
