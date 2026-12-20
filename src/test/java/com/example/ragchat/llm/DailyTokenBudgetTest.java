package com.example.ragchat.llm;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class DailyTokenBudgetTest {

    @Test
    void roomShrinksAsTokensAreRecordedAndComesBackTheNextUtcDay() {
        ResilienceTest.MutableClock clock = new ResilienceTest.MutableClock(); // 2026-01-01T00:00:00Z
        DailyTokenBudget budget = new DailyTokenBudget(1000, clock);

        assertThat(budget.hasRoom()).isTrue();
        budget.record(600);
        assertThat(budget.hasRoom()).isTrue();
        budget.record(500);
        assertThat(budget.hasRoom()).isFalse();
        assertThat(budget.used()).isEqualTo(1100);

        clock.advance(Duration.ofHours(23));
        assertThat(budget.hasRoom()).isFalse();   // still the same UTC day
        clock.advance(Duration.ofHours(2));
        assertThat(budget.hasRoom()).isTrue();    // new day
        assertThat(budget.used()).isZero();
    }

    @Test
    void zeroMeansUnlimited() {
        DailyTokenBudget budget = new DailyTokenBudget(0, new ResilienceTest.MutableClock());
        budget.record(Long.MAX_VALUE / 2);
        assertThat(budget.hasRoom()).isTrue();
    }
}
