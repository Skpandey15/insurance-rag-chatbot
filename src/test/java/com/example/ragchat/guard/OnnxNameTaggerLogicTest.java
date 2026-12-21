package com.example.ragchat.guard;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** The parts of {@link OnnxNameTagger} that need no model: the case rewrite and the cutting of a text into windows. */
class OnnxNameTaggerLogicTest {

    // ------------------------------------------------------------------ restoreCase

    @Test
    void allLowerCaseGetsACapitalAtTheStartOfEachWord() {
        assertThat(OnnxNameTagger.restoreCase("my name is john smith")).isEqualTo("My Name Is John Smith");
    }

    @Test
    void allCapitalsBecomeCapitalisedWords() {
        assertThat(OnnxNameTagger.restoreCase("MY NAME IS JOHN SMITH")).isEqualTo("My Name Is John Smith");
    }

    @Test
    void mixedCaseIsLeftAlone() {
        String text = "My name is John smith";
        assertThat(OnnxNameTagger.restoreCase(text)).isSameAs(text);
    }

    @Test
    void textWithoutCasedLettersIsLeftAlone() {
        for (String text : List.of("", "12345 -- 678", "!!!", "日本語のテキスト", "😀😀")) {
            assertThat(OnnxNameTagger.restoreCase(text)).isSameAs(text);
        }
    }

    @Test
    void hyphensAndApostrophesAreHandledLikeInNames() {
        assertThat(OnnxNameTagger.restoreCase("maria garcia-lopez and o'brien's car")).isEqualTo("Maria Garcia-Lopez And O'brien's Car");
        assertThat(OnnxNameTagger.restoreCase("john\u2019s car")).isEqualTo("John\u2019s Car");
    }

    @Test
    void aWordAfterADigitStaysInTheSameWord() {
        assertThat(OnnxNameTagger.restoreCase("claim 12ab done")).isEqualTo("Claim 12ab Done");
    }

    @Test
    void theResultAlwaysHasTheLengthOfTheInputSoOffsetsStayValid() {
        // characters whose case mapping is odd: sharp s, dotted capital I, final sigma, digraph, ligature, surrogate pairs
        String awkward = "stra\u00dfe \u0130stanbul \u03a3\u03af\u03c3\u03c5\u03c6\u03bf\u03c2 \u01c6 \ufb01 \ud83d\ude00 \ud835\udc00bc";
        for (String text : List.of(awkward, awkward.toUpperCase(), awkward.toLowerCase())) {
            assertThat(OnnxNameTagger.restoreCase(text)).hasSameSizeAs(text);
        }
        Random random = new Random(42);
        String alphabet = "abcXYZ \u00df\u0130\u03c2\u01c6\ufb01-'\u2019 1234\n\t\ud83d\ude00\u00e9\u00c9";
        for (int i = 0; i < 20_000; i++) {
            StringBuilder sb = new StringBuilder();
            int n = random.nextInt(40);
            for (int k = 0; k < n; k++) {
                sb.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            String text = sb.toString();
            assertThat(OnnxNameTagger.restoreCase(text)).as("length of the rewrite of %s", text).hasSameSizeAs(text);
        }
    }

    // ------------------------------------------------------------------ windows

    private static int covered(List<int[]> windows) {
        return windows.isEmpty() ? 0 : windows.get(windows.size() - 1)[1];
    }

    @Test
    void aShortTextIsOneWindow() {
        var w = OnnxNameTagger.windows("hello there");
        assertThat(w).hasSize(1);
        assertThat(w.get(0)).containsExactly(0, 11);
    }

    @Test
    void anEmptyTextHasNoWindow() {
        assertThat(OnnxNameTagger.windows("")).isEmpty();
    }

    @Test
    void windowsTouchWithoutGapOrOverlapAndAreNeverLongerThanTheLimit() {
        String text = ("word ".repeat(400)).trim();
        var w = OnnxNameTagger.windows(text);
        assertThat(w.size()).isGreaterThan(1);
        int previousEnd = 0;
        for (int[] win : w) {
            assertThat(win[0]).isEqualTo(previousEnd);
            assertThat(win[1] - win[0]).isBetween(1, OnnxNameTagger.WINDOW_CHARS);
            previousEnd = win[1];
        }
        assertThat(previousEnd).isEqualTo(text.length());
    }

    @Test
    void aWindowEndsAfterWhitespaceSoAWordIsNotCutInTwo() {
        String text = ("abcdefghi ".repeat(100)).trim();                     // words of 9 letters: a cut inside a word would be easy
        for (int[] win : OnnxNameTagger.windows(text)) {
            if (win[1] < text.length()) {
                assertThat(Character.isWhitespace(text.charAt(win[1] - 1))).as("window %d..%d ends after a space", win[0], win[1]).isTrue();
            }
        }
    }

    @Test
    void aTextWithoutSpacesIsCutAtTheLimit() {
        var w = OnnxNameTagger.windows("x".repeat(1_300));
        assertThat(w).hasSize(3);
        assertThat(w.get(0)).containsExactly(0, OnnxNameTagger.WINDOW_CHARS);
    }

    @Test
    void onlyTheFirstPartOfAVeryLongTextIsExamined() {
        var w = OnnxNameTagger.windows("word ".repeat(2_000_000));
        assertThat(covered(w)).isLessThanOrEqualTo(OnnxNameTagger.MAX_TOTAL_CHARS);
        assertThat(covered(w)).isGreaterThan(OnnxNameTagger.MAX_TOTAL_CHARS - OnnxNameTagger.WINDOW_CHARS);
        assertThat(w.size()).isLessThanOrEqualTo(OnnxNameTagger.MAX_TOTAL_CHARS / (OnnxNameTagger.WINDOW_CHARS / 2));
    }

    @Test
    void windowsOfRandomTextAlwaysTileTheExaminedPart() {
        Random random = new Random(7);
        String alphabet = "ab cd\n\t \u00e9\ud83d\ude00";
        for (int i = 0; i < 300; i++) {
            StringBuilder sb = new StringBuilder();
            int n = random.nextInt(12_000);
            for (int k = 0; k < n; k++) {
                sb.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            String text = sb.toString();
            var w = OnnxNameTagger.windows(text);
            int end = 0;
            for (int[] win : w) {
                assertThat(win[0]).isEqualTo(end);
                assertThat(win[1]).isGreaterThan(win[0]);
                assertThat(win[1] - win[0]).isLessThanOrEqualTo(OnnxNameTagger.WINDOW_CHARS);
                end = win[1];
            }
            assertThat(end).isEqualTo(Math.min(text.length(), OnnxNameTagger.MAX_TOTAL_CHARS));
        }
    }
}
