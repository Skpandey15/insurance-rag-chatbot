package com.example.ragchat.guard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.IntFunction;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The cost of redaction must grow with the length of the text, not with its square. Found 2026-12-21: the e-mail pattern tried every
 * start position inside a long run of letters or digits and the birth-date pattern split a run of spaces between two {@code \s*} in every
 * possible way; a 40,000-character comment took 5 to 33 seconds, and the feedback comment was redacted BEFORE it was cut to 500 characters
 * (see FeedbackController), so one request of a few hundred kilobytes could keep a CPU busy for hours.
 *
 * <p>The size and the bound are chosen so that linear cost passes with a wide margin on a slow CI machine (the fixed code needs about
 * 20 ms for 160,000 characters; the bound is 2 s) and quadratic cost cannot (the old code needed over a minute).
 */
class PiiRedactorCostTest {

    private final PiiRedactor redactor = new PiiRedactor();

    private static final int N = 160_000;

    /** Text shaped to make a backtracking engine work hard, one entry per pattern or pair of patterns in PiiRedactor. */
    private static Map<String, IntFunction<String>> hostile() {
        Map<String, IntFunction<String>> g = new LinkedHashMap<>();
        g.put("a run of letters", n -> "a".repeat(n));
        g.put("a run of digits", n -> "1".repeat(n));
        g.put("a run of dashes", n -> "-".repeat(n));
        g.put("digits and dots", n -> "1.".repeat(n / 2));
        g.put("a run of spaces", n -> " ".repeat(n));
        g.put("born, then spaces, then x", n -> "born" + " ".repeat(n) + "x");
        g.put("born, then spaces, then a digit", n -> "born" + " ".repeat(n) + "1");
        g.put("DOB: then spaces", n -> "DOB:" + " ".repeat(n) + "x");
        g.put("born is born is ...", n -> "born is ".repeat(n / 8));
        g.put("policy then a long token", n -> "policy " + "A".repeat(n));
        g.put("policy policy ...", n -> "policy ".repeat(n / 7));
        g.put("a@a@a@ ...", n -> "a@".repeat(n / 2));
        g.put("a@b then letters, no dot", n -> "a@b" + "c".repeat(n));
        g.put("a@b. then digits", n -> "a@b." + "1".repeat(n));
        g.put("12 then letters then St", n -> "12 " + "a".repeat(n) + " St");
        g.put("12 then letters, no street word", n -> "12 " + "a".repeat(n));
        g.put("1 a 1 a ...", n -> "1 a ".repeat(n / 4));
        g.put("12 a b c d 12 a b c d ...", n -> "12 a b c d ".repeat(n / 11));
        g.put("12345 12345 ... St", n -> "12345 ".repeat(n / 6) + "St");
        g.put("1 Main St Apt then digits", n -> "1 Main St Apt " + "1".repeat(n));
        g.put("1 Main St, then letters", n -> "1 Main St, " + "a".repeat(n));
        g.put("1 Main St,a, ...", n -> "1 Main St,a,".repeat(n / 12));
        g.put("P.O. then spaces", n -> "P.O." + " ".repeat(n) + "x");
        g.put("many open brackets", n -> "(".repeat(n));
        g.put("1-1-1- ...", n -> "1-".repeat(n / 2));
        return g;
    }

    @Test
    void hostileTextCostsAboutAsMuchAsItsLengthNotItsSquare() {
        for (var e : hostile().entrySet()) {
            String text = e.getValue().apply(N);
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> redactor.redact(text), "160,000 characters of: " + e.getKey());
        }
    }

    // ---- the fix must not change WHAT is redacted: the old patterns, copied here, are the reference

    private static final Pattern OLD_EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final String MONTH = "(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?"
            + "|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)";
    private static final String DATE = "(?:\\d{1,2}[/.-]\\d{1,2}[/.-](?:\\d{4}|\\d{2})"
            + "|\\d{4}-\\d{1,2}-\\d{1,2}"
            + "|" + MONTH + "\\.?\\s+\\d{1,2}(?:st|nd|rd|th)?,?\\s+\\d{4}"
            + "|\\d{1,2}(?:st|nd|rd|th)?\\s+(?:of\\s+)?" + MONTH + "\\.?,?\\s+\\d{4})";
    private static final Pattern OLD_DOB = Pattern.compile("(?i)\\b((?:d\\.?o\\.?b\\.?|date\\s+of\\s+birth|birth\\s?date|birthday|born)"
            + "(?:\\s+(?:is|was|on|falls|the)){0,3}\\s*[:=(-]?\\s*)" + DATE + "\\b");

    @Test
    void emailsAreFoundExactlyWhereTheOldPatternFoundThem() {
        // Shaped like addresses and then damaged: letters a to c and the punctuation an address uses, plus spaces and stray "@". No digits, so no
        // other pattern can fire, and none of "born", "policy" or "claim" can be spelled.
        char[] local = {'a', 'b', 'c', 'a', 'b', 'c', '.', '-', '+', '%', '_'};
        char[] domain = {'a', 'b', 'c', 'a', 'b', 'c', '.', '-'};
        char[] around = {' ', ' ', '(', ')', ',', ';', ':', '@', '.', '_', 'a'};
        Random random = new Random(20261221);
        int emails = 0;
        for (int i = 0; i < 40_000; i++) {
            StringBuilder sb = new StringBuilder();
            for (int j = random.nextInt(4); j > 0; j--) {
                sb.append(around[random.nextInt(around.length)]);
            }
            for (int j = random.nextInt(8); j > 0; j--) {
                sb.append(local[random.nextInt(local.length)]);
            }
            sb.append(random.nextInt(12) == 0 ? "" : "@");
            for (int j = random.nextInt(10); j > 0; j--) {
                sb.append(domain[random.nextInt(domain.length)]);
            }
            if (random.nextInt(4) == 0) {
                sb.append("@").append("ab.cd");
            }
            for (int j = random.nextInt(4); j > 0; j--) {
                sb.append(around[random.nextInt(around.length)]);
            }
            String s = sb.toString();
            String expected = OLD_EMAIL.matcher(s).replaceAll("[EMAIL]");
            assertThat(redactor.redact(s)).as("input: \"" + s + "\"").isEqualTo(expected);
            if (expected.contains("[EMAIL]")) {
                emails++;
            }
        }
        assertThat(emails).as("the random strings really did contain addresses to compare").isGreaterThan(3_000);
    }

    @Test
    void anAddressGluedToTheEndOfThePreviousOneIsStillFound() {
        // A lookbehind that only lets a match begin where a run begins would skip the second address here.
        assertThat(redactor.redact("a@b.cc-d@e.ff")).isEqualTo("[EMAIL][EMAIL]");
    }

    @Test
    void aLocalPartLongerThanSixtyFourCharactersIsStillRedactedFromItsLast64() {
        String local = "x".repeat(100);
        String out = redactor.redact("mail " + local + "@example.com now");
        assertThat(out).contains("[EMAIL]").doesNotContain("@").doesNotContain("x".repeat(65));   // 36 leading characters may remain; the address does not
    }

    @Test
    void realAddressesInAwkwardSurroundingsAreStillRedacted() {
        for (String s : List.of("mail jo.smith+claims@ex-ample.co.uk please", "(jo@x.com)", "x=jo@x.com;", "_jo@x.com", "a%b@x.io.", "JO@X.COM",
                "first.last@sub.domain.example.org", "see:jo@x.com,bob@y.net")) {
            assertThat(redactor.redact(s)).as(s).contains("[EMAIL]").doesNotContain("@");
        }
    }

    @Test
    void birthDatesAreFoundExactlyWhereTheOldPatternFoundThem() {
        List<String> tokens = List.of("born", "DOB", "dob.", "date of birth", "birthday", "birth date", "is", "was", "on", "the", "falls", "(", "-", ":", "=",
                " ", "  ", "\t", "3/4/1985", "03-04-85", "March 4, 1985", "4th of March 1985", "1985-03-04", "x", "my", "12");
        Random random = new Random(20261222);
        int found = 0;
        for (int i = 0; i < 40_000; i++) {
            StringBuilder sb = new StringBuilder();
            for (int j = 0, len = 1 + random.nextInt(7); j < len; j++) {
                sb.append(tokens.get(random.nextInt(tokens.size()))).append(' ');   // always spaced: "12" + "03-04-85" would form a phone number
            }
            String s = sb.toString();
            if (s.chars().filter(Character::isDigit).count() >= 10) {
                continue;   // ten or more digits can read as a phone or card number: another pattern, not what is compared here
            }
            String expected = OLD_DOB.matcher(s).replaceAll("$1[DOB]");
            assertThat(redactor.redact(s)).as("input: \"" + s + "\"").isEqualTo(expected);
            if (expected.contains("[DOB]")) {
                found++;
            }
        }
        assertThat(found).as("the random strings really did contain birth dates to compare").isGreaterThan(1_000);
    }
}
