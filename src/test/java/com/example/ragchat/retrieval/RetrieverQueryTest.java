package com.example.ragchat.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RetrieverQueryTest {

    @Test
    void buildsAnOrQueryFromSignificantTerms() {
        assertThat(Retriever.toOrTsQuery("What's the hail deductible?")).isEqualTo("what | the | hail | deductible");
    }

    @Test
    void dropsShortTokensAndPunctuationSoItCannotBreakTsquerySyntax() {
        assertThat(Retriever.toOrTsQuery("a & b | (c) !! 'quoted'")).isEqualTo("quoted");
    }
}
