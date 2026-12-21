package com.example.ragchat.guard;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** How {@link PiiRedactor} uses a {@link NameTagger}: what it replaces, in which order, and what it does when the tagger misbehaves. */
class PiiRedactorNamesTest {

    private static NameTagger finding(String... words) {
        return text -> {
            List<NameTagger.Span> out = new ArrayList<>();
            for (String w : words) {
                int from = 0;
                int at;
                while ((at = text.indexOf(w, from)) >= 0) {
                    out.add(new NameTagger.Span(at, at + w.length()));
                    from = at + w.length();
                }
            }
            return out;
        };
    }

    private static NameTagger fixed(NameTagger.Span... spans) {
        return text -> List.of(spans);
    }

    @Test
    void aNameBecomesAPlaceholder() {
        var redactor = new PiiRedactor(finding("John Smith"));
        assertThat(redactor.redact("My name is John Smith, please help")).isEqualTo("My name is [NAME], please help");
    }

    @Test
    void severalNamesAreAllReplacedAndTheRestIsKeptExactly() {
        var redactor = new PiiRedactor(finding("Ann", "Robert Lee", "Zoe"));
        assertThat(redactor.redact("Ann, Robert Lee and Zoe: hello Ann")).isEqualTo("[NAME], [NAME] and [NAME]: hello [NAME]");
    }

    @Test
    void namesAreFoundAfterThePatternsHaveRun() {
        List<String> seen = new ArrayList<>();
        var redactor = new PiiRedactor(text -> {
            seen.add(text);
            return List.of();
        });
        redactor.redact("I am Jane, mail jane@example.com, ssn 123-45-6789, born 03/04/1985");
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0)).contains("[EMAIL]", "[SSN]", "[DOB]").doesNotContain("jane@example.com", "123-45-6789", "03/04/1985");
    }

    @Test
    void theOffsetsRefertoTheTextAfterThePatternsNotTheOriginal() {
        // the e-mail address is longer than its placeholder, so offsets into the original text would land in the wrong place
        var redactor = new PiiRedactor(finding("Dana"));
        assertThat(redactor.redact("very.long.address.indeed@example.com wrote that Dana called")).isEqualTo("[EMAIL] wrote that [NAME] called");
    }

    @Test
    void withoutATaggerNothingChanges() {
        assertThat(new PiiRedactor().redact("My name is John Smith")).isEqualTo("My name is John Smith");
        assertThat(new PiiRedactor(NameTagger.NONE).redact("My name is John Smith")).isEqualTo("My name is John Smith");
    }

    @Test
    void theTaggerIsNotAskedAboutEmptyText() {
        var redactor = new PiiRedactor(text -> {
            throw new AssertionError("must not be called");
        });
        assertThat(redactor.redact("")).isEmpty();
        assertThat(redactor.redact(null)).isNull();
    }

    @Test
    void aTaggerThatThrowsLeavesThePatternRedactedTextAndNoException() {
        var redactor = new PiiRedactor(text -> {
            throw new IllegalStateException("model went away");
        });
        assertThat(redactor.redact("John Smith, mail a@b.co")).isEqualTo("John Smith, mail [EMAIL]");
    }

    @Test
    void spansOutsideTheTextAreIgnored() {
        String text = "hello John";
        assertThat(new PiiRedactor(fixed(new NameTagger.Span(6, 99))).redact(text)).isEqualTo(text);
        assertThat(new PiiRedactor(fixed(new NameTagger.Span(-3, 4))).redact(text)).isEqualTo(text);
    }

    @Test
    void aSpanThatCannotBeAppliedDoesNotStopTheValidOnesFromBeingApplied() {
        var redactor = new PiiRedactor(fixed(new NameTagger.Span(-3, 4), new NameTagger.Span(6, 10), new NameTagger.Span(7, 999)));
        assertThat(redactor.redact("hello John end")).isEqualTo("hello [NAME] end");
    }

    @Test
    void emptyOrBackwardsSpansAreIgnored() {
        String text = "hello John";
        assertThat(new PiiRedactor(fixed(new NameTagger.Span(6, 6))).redact(text)).isEqualTo(text);
        assertThat(new PiiRedactor(fixed(new NameTagger.Span(10, 6))).redact(text)).isEqualTo(text);
    }

    @Test
    void overlappingSpansBecomeOneSoNoPartOfTheNameIsLeftBehind() {
        // "John Smith" at 6..16 and "Smith Jr" at 11..19 overlap
        var redactor = new PiiRedactor(fixed(new NameTagger.Span(6, 16), new NameTagger.Span(11, 19)));
        assertThat(redactor.redact("hello John Smith Jr end")).isEqualTo("hello [NAME] end");
        var nested = new PiiRedactor(fixed(new NameTagger.Span(6, 19), new NameTagger.Span(8, 12)));
        assertThat(nested.redact("hello John Smith Jr end")).isEqualTo("hello [NAME] end");
    }

    @Test
    void spansThatOnlyTouchStaySeparate() {
        var redactor = new PiiRedactor(fixed(new NameTagger.Span(0, 4), new NameTagger.Span(4, 9)));
        assertThat(redactor.redact("JohnSmith ok")).isEqualTo("[NAME][NAME] ok");
    }

    @Test
    void spansInAnyOrderGiveTheSameResult() {
        var a = new PiiRedactor(fixed(new NameTagger.Span(0, 3), new NameTagger.Span(8, 12)));
        var b = new PiiRedactor(fixed(new NameTagger.Span(8, 12), new NameTagger.Span(0, 3)));
        String text = "Ann met Zoey today";
        assertThat(a.redact(text)).isEqualTo("[NAME] met [NAME] today").isEqualTo(b.redact(text));
    }

    @Test
    void theSameSpanTwiceIsReplacedOnce() {
        var redactor = new PiiRedactor(fixed(new NameTagger.Span(6, 10), new NameTagger.Span(6, 10)));
        assertThat(redactor.redact("hello John end")).isEqualTo("hello [NAME] end");
    }

    @Test
    void aTaggerReturningNullIsTreatedAsAFailureNotACrash() {
        Function<String, List<NameTagger.Span>> returnsNull = t -> null;
        var redactor = new PiiRedactor(returnsNull::apply);
        assertThat(redactor.redact("John Smith")).isEqualTo("John Smith");
    }
}
