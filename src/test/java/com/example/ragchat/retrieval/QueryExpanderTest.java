package com.example.ragchat.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class QueryExpanderTest {

    private static QueryExpander expander(String... lines) {
        return new QueryExpander(QueryExpander.parse(List.of(lines)));
    }

    private static final QueryExpander SAMPLE = expander(
            "# a comment",
            "",
            "rear-ended, fender bender, crashed\tcollision accident",
            "money back, refunded\trefund premium",
            "deer\tanimal comprehensive");

    @Test
    void translatesCustomerWordsIntoDocumentTerms() {
        var e = SAMPLE.expand("Someone rear-ended me, who pays?");
        assertThat(e.addedTerms()).containsExactly("collision", "accident");
        assertThat(e.augment("Someone rear-ended me")).isEqualTo("Someone rear-ended me collision accident");
    }

    @Test
    void phrasesMustMatchAsWholeWordsInOrder() {
        assertThat(SAMPLE.expand("My bender at the fender").addedTerms()).isEmpty();      // order matters
        assertThat(SAMPLE.expand("Is there a deerstalker discount?").addedTerms()).isEmpty(); // no partial words
        assertThat(SAMPLE.expand("I hit a deer").addedTerms()).containsExactly("animal", "comprehensive");
    }

    @Test
    void ignoresCaseAndSimpleEndings() {
        assertThat(SAMPLE.expand("we crashed yesterday").addedTerms()).containsExactly("collision", "accident");
        assertThat(SAMPLE.expand("we keep CRASHING").addedTerms()).containsExactly("collision", "accident"); // same stem
        assertThat(SAMPLE.expand("Fender-Bender last night").addedTerms()).containsExactly("collision", "accident");
    }

    @Test
    void doesNotRepeatTermsTheQuestionAlreadyHas() {
        var e = SAMPLE.expand("I was rear-ended in a collision");
        assertThat(e.addedTerms()).containsExactly("accident");
    }

    @Test
    void remembersWhichQuestionWordsWereTranslated() {
        var e = SAMPLE.expand("Do I get my money back?");
        // 'money' and 'back' are now explained by the document terms, in the same stemmed form the coverage check uses
        assertThat(e.equivalents()).containsKeys("money", "back");
        assertThat(e.equivalents().get("money")).contains("refund", "premium");
    }

    @Test
    void emptyOrMalformedLexiconIsHarmless() {
        assertThat(expander().expand("anything").isEmpty()).isTrue();
        assertThat(expander("no tab here", "\tno phrase", "phrase only\t").entryCount()).isZero();
        assertThat(SAMPLE.expand("  ").isEmpty()).isTrue();
    }
}
