package com.example.ragchat.chat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class QuestionScopeTest {

    @Test
    void aStateNamedInTheQuestionBeatsTheProfile() {
        assertThat(QuestionScope.resolve("In Texas, what collision deductible options are there?", "CA", "auto"))
                .isEqualTo(new QuestionScope.Scope("TX", "auto"));
        assertThat(QuestionScope.resolve("What about in TX?", "CA", null)).isEqualTo(new QuestionScope.Scope("TX", null));
        assertThat(QuestionScope.resolve("Is hail covered in california?", "TX", "auto")).isEqualTo(new QuestionScope.Scope("CA", "auto"));
    }

    @Test
    void aProductNamedInTheQuestionBeatsTheProfile() {
        assertThat(QuestionScope.resolve("What about for renters?", "CA", "home")).isEqualTo(new QuestionScope.Scope("CA", "renters"));
        assertThat(QuestionScope.resolve("Does homeowners insurance cover my car?", null, "auto")).isEqualTo(new QuestionScope.Scope(null, "home"));
        assertThat(QuestionScope.resolve("Is a rental car covered under my auto policy?", "CA", "home")).isEqualTo(new QuestionScope.Scope("CA", "auto"));
    }

    @Test
    void nothingNamedKeepsTheProfile() {
        assertThat(QuestionScope.resolve("What deductible options do I have?", "CA", "auto")).isEqualTo(new QuestionScope.Scope("CA", "auto"));
        // a bare "car" or "home" is not a product choice
        assertThat(QuestionScope.resolve("My car is parked in my home garage, is it covered?", "TX", "renters"))
                .isEqualTo(new QuestionScope.Scope("TX", "renters"));
    }

    @Test
    void twoStatesOrTwoProductsDropTheFilterSoBothAreSearched() {
        assertThat(QuestionScope.resolve("Do Texas and California differ on collision?", "CA", "auto"))
                .isEqualTo(new QuestionScope.Scope(null, "auto"));
        assertThat(QuestionScope.resolve("Renters or homeowners, which has a lower deductible?", "CA", "auto"))
                .isEqualTo(new QuestionScope.Scope("CA", null));
    }

    @Test
    void lowercaseAbbreviationsAreNotStates() {
        // "ca" / "tx" in lower case are too ambiguous; only the capitalised abbreviations count
        assertThat(QuestionScope.resolve("what does ca mean", "TX", null)).isEqualTo(new QuestionScope.Scope("TX", null));
    }
}
