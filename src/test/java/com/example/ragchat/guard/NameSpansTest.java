package com.example.ragchat.guard;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The span logic alone: what the model said about each token, turned into character ranges. No model is needed. */
class NameSpansTest {

    /** Builds the token arrays for a sentence written as words, each word being "piece|piece" for a word the tokenizer splits. */
    private record Sentence(String text, String[] labels, long[] wordIds, int[] starts, int[] ends) {}

    /**
     * @param words  e.g. "My", "Ola|f", "went" (a bar splits a word into pieces)
     * @param labels one label per piece in order, e.g. "O", "B-PER", "I-PER", "O"
     */
    private static Sentence sentence(List<String> words, List<String> labels) {
        StringBuilder text = new StringBuilder();
        List<Integer> starts = new ArrayList<>();
        List<Integer> ends = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        // two special tokens around the sentence, as the real tokenizer adds ([CLS] and [SEP]): empty ranges, word id -1
        starts.add(0);
        ends.add(0);
        ids.add(-1L);
        long word = 0;
        for (String w : words) {
            if (text.length() > 0) {
                text.append(' ');
            }
            for (String piece : w.split("\\|")) {
                starts.add(text.length());
                text.append(piece);
                ends.add(text.length());
                ids.add(word);
            }
            word++;
        }
        starts.add(text.length());
        ends.add(text.length());
        ids.add(-1L);
        List<String> all = new ArrayList<>();
        all.add("O");
        all.addAll(labels);
        all.add("O");
        assertThat(all).as("one label per piece").hasSize(starts.size());
        return new Sentence(text.toString(), all.toArray(String[]::new), ids.stream().mapToLong(Long::longValue).toArray(),
                starts.stream().mapToInt(Integer::intValue).toArray(), ends.stream().mapToInt(Integer::intValue).toArray());
    }

    private static List<String> found(Sentence s) {
        return NameSpans.personSpans(s.labels(), s.wordIds(), s.starts(), s.ends()).stream().map(sp -> s.text().substring(sp.start(), sp.end())).toList();
    }

    @Test
    void aNameOfTwoWordsIsOneSpan() {
        var s = sentence(List.of("I", "am", "John", "Smith", "today"), List.of("O", "O", "B-PER", "I-PER", "O"));
        assertThat(found(s)).containsExactly("John Smith");
    }

    @Test
    void twoNamesNextToEachOtherAreTwoSpansWhenTheSecondBegins() {
        var s = sentence(List.of("John", "Smith", "Mary", "Jones"), List.of("B-PER", "I-PER", "B-PER", "I-PER"));
        assertThat(found(s)).containsExactly("John Smith", "Mary Jones");
    }

    @Test
    void namesSeparatedByOtherWordsAreSeparateSpans() {
        var s = sentence(List.of("John", "and", "Mary"), List.of("B-PER", "O", "B-PER"));
        assertThat(found(s)).containsExactly("John", "Mary");
    }

    @Test
    void aWordSplitIntoPiecesIsJudgedByItsFirstPieceAndKeepsAllItsPieces() {
        // "Olufemi" tokenised as Olu|fe|mi, the later pieces labelled O by the model: the whole word is still part of the name
        var s = sentence(List.of("call", "Olu|fe|mi", "Adeyemi"), List.of("O", "B-PER", "O", "O", "I-PER"));
        assertThat(found(s)).containsExactly("Olufemi Adeyemi");
    }

    @Test
    void aLaterPieceOfAnOrdinaryWordCannotStartAName() {
        var s = sentence(List.of("claim", "pay|ment"), List.of("O", "O", "B-PER"));
        assertThat(found(s)).isEmpty();
    }

    @Test
    void aWordSplitIntoPiecesAfterANameDoesNotJoinTheName() {
        var s = sentence(List.of("John", "pay|ment"), List.of("B-PER", "O", "I-PER"));
        assertThat(found(s)).containsExactly("John");
    }

    @Test
    void continuationWithoutABeginningStartsASpan() {
        var s = sentence(List.of("thanks", "Smith"), List.of("O", "I-PER"));
        assertThat(found(s)).containsExactly("Smith");
    }

    @Test
    void continuationAfterAGapDoesNotReachBackAcrossIt() {
        var s = sentence(List.of("John", "went", "Smith"), List.of("B-PER", "O", "I-PER"));
        assertThat(found(s)).containsExactly("John", "Smith");
    }

    @Test
    void otherEntityKindsAreIgnored() {
        var s = sentence(List.of("Allstate", "in", "Texas", "Hurricane"), List.of("B-ORG", "O", "B-LOC", "B-MISC"));
        assertThat(found(s)).isEmpty();
    }

    @Test
    void anotherKindOfEntityInTheMiddleEndsTheName() {
        var s = sentence(List.of("John", "Texas", "Smith"), List.of("B-PER", "B-LOC", "I-PER"));
        assertThat(found(s)).containsExactly("John", "Smith");
    }

    @Test
    void specialTokensNeverFormASpanEvenIfLabelledAsAName() {
        var s = sentence(List.of("hello"), List.of("O"));
        s.labels()[0] = "B-PER";                       // [CLS]
        s.labels()[s.labels().length - 1] = "I-PER";   // [SEP]
        assertThat(found(s)).isEmpty();
    }

    @Test
    void aSpecialTokenWithATextRangeIsStillIgnoredWhateverItIsLabelled() {
        var s = sentence(List.of("hello"), List.of("O"));
        int last = s.labels().length - 1;
        s.labels()[0] = "B-PER";                       // [CLS] with a range that is not empty
        s.starts()[0] = 0;
        s.ends()[0] = 5;
        s.labels()[last] = "B-PER";                    // [SEP] after a real word, also with a range
        s.starts()[last] = 5;
        s.ends()[last] = 6;
        assertThat(found(s)).isEmpty();
    }

    @Test
    void aNameThatIsAWordSplitIntoPiecesIsReportedWithAllItsPieces() {
        var s = sentence(List.of("call", "Olu|fe|mi", "now"), List.of("O", "B-PER", "O", "O", "O"));
        assertThat(found(s)).containsExactly("Olufemi");
    }

    @Test
    void aTokenWithNoTextIsSkipped() {
        var s = sentence(List.of("John", "Smith"), List.of("B-PER", "I-PER"));
        s.ends()[2] = s.starts()[2];                   // "Smith" has no characters: nothing to redact
        assertThat(found(s)).containsExactly("John");
    }

    @Test
    void aNameAtTheVeryEndIsReported() {
        var s = sentence(List.of("ask", "for", "Mary"), List.of("O", "O", "B-PER"));
        assertThat(found(s)).containsExactly("Mary");
    }

    @Test
    void aNameAtTheVeryStartIsReported() {
        var s = sentence(List.of("Mary", "called"), List.of("B-PER", "O"));
        assertThat(found(s)).containsExactly("Mary");
    }

    @Test
    void nothingToReportForEmptyInput() {
        assertThat(NameSpans.personSpans(new String[0], new long[0], new int[0], new int[0])).isEmpty();
    }

    @Test
    void spansAreInTextOrderAndDoNotOverlap() {
        var s = sentence(List.of("A", "B", "x", "C", "D", "y", "E"), List.of("B-PER", "I-PER", "O", "B-PER", "I-PER", "O", "B-PER"));
        var spans = NameSpans.personSpans(s.labels(), s.wordIds(), s.starts(), s.ends());
        assertThat(spans).hasSize(3);
        for (int i = 1; i < spans.size(); i++) {
            assertThat(spans.get(i).start()).isGreaterThanOrEqualTo(spans.get(i - 1).end());
        }
    }
}
