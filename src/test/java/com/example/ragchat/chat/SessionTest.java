package com.example.ragchat.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.llm.Turn;
import java.util.List;
import org.junit.jupiter.api.Test;

class SessionTest {

    @Test
    void aNewSessionHasNoSubject() {
        assertThat(new Session().subject()).isNull();
    }

    @Test
    void pinningReplacesThePreviousSubjectAndIgnoresBlanks() {
        Session s = new Session();
        s.pinSubject("What deductible options do I have for collision coverage?");
        s.pinSubject("What about rental cars?");
        assertThat(s.subject()).isEqualTo("What about rental cars?");
        s.pinSubject(null);
        s.pinSubject("   ");
        assertThat(s.subject()).isEqualTo("What about rental cars?");
    }

    @Test
    void aRestoredSessionKeepsItsSubjectStateAndTurns() {
        Session s = Session.restore(List.of(new Turn("user", "hello"), new Turn("assistant", "hi")), "CA", "auto", "the subject", "owner-1");
        assertThat(s.subject()).isEqualTo("the subject");
        assertThat(s.state()).isEqualTo("CA");
        assertThat(s.product()).isEqualTo("auto");
        assertThat(s.owner()).isEqualTo("owner-1");
        assertThat(s.recentTurns(10)).hasSize(2);
    }

    @Test
    void theFirstClaimOnAConversationWinsAndIsNeverChanged() {
        Session s = new Session();
        assertThat(s.owner()).isNull();
        s.claim(null);
        s.claim("  ");
        assertThat(s.owner()).isNull();
        s.claim("alice");
        s.claim("mallory");
        assertThat(s.owner()).isEqualTo("alice");
    }

    @Test
    void hasTurnsTellsAFreshSessionFromAnUsedOne() {
        Session s = new Session();
        assertThat(s.hasTurns()).isFalse();
        s.addExchange("q", "a");
        assertThat(s.hasTurns()).isTrue();
    }

    @Test
    void theSubjectSurvivesMoreExchangesThanTheWindowHolds() {
        Session s = new Session();
        s.pinSubject("What deductible options do I have for collision coverage?");
        for (int i = 0; i < 20; i++) {
            s.addExchange("What is its deductible range?", "The same options apply.");
        }
        assertThat(s.recentTurns(12)).hasSize(12)
                .noneMatch(t -> t.content().contains("collision"));          // the window really has lost the original question
        assertThat(s.subject()).contains("collision");                       // the pinned subject has not
    }
}
