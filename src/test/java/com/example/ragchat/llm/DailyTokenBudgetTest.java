package com.example.ragchat.llm;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class DailyTokenBudgetTest {

    /** A ledger in memory that stands for the shared table. */
    private static final class Ledger implements TokenLedger {
        final java.util.Map<java.time.LocalDate, Long> days = new java.util.HashMap<>();
        boolean down;
        Boolean interruptedDuringWrite;

        @Override
        public long add(java.time.LocalDate day, long tokens) {
            interruptedDuringWrite = Thread.currentThread().isInterrupted();
            if (down) throw new IllegalStateException("database down");
            return days.merge(day, tokens, Long::sum);
        }

        @Override
        public long total(java.time.LocalDate day) {
            if (down) throw new IllegalStateException("database down");
            return days.getOrDefault(day, 0L);
        }
    }

    @Test
    void twoInstancesShareOneBudgetAndARestartDoesNotForgetIt() {
        Ledger ledger = new Ledger();
        var clock = new ResilienceTest.MutableClock();
        DailyTokenBudget first = new DailyTokenBudget(1000, clock, ledger);
        DailyTokenBudget second = new DailyTokenBudget(1000, clock, ledger);

        first.record(600);
        assertThat(second.hasRoom()).isTrue();
        second.record(600);

        assertThat(first.hasRoom()).as("the other instance's spend counts").isFalse();
        assertThat(first.used()).isEqualTo(1200);
        assertThat(new DailyTokenBudget(1000, clock, ledger).hasRoom()).as("a new pod sees it too").isFalse();
        clock.advance(java.time.Duration.ofDays(1));
        assertThat(first.hasRoom()).as("a new day").isTrue();
    }

    @Test
    void whenTheLedgerCannotBeReachedTheInstanceStillHoldsItsOwnSpendToTheLimit() {
        Ledger ledger = new Ledger();
        DailyTokenBudget budget = new DailyTokenBudget(1000, new ResilienceTest.MutableClock(), ledger);
        ledger.down = true;

        budget.record(1000);

        assertThat(budget.used()).isEqualTo(1000);
        assertThat(budget.hasRoom()).isFalse();
    }

    @Test
    void spendIsWrittenEvenOnAThreadTheDeadlineInterruptedAndTheFlagIsKept() {
        Ledger ledger = new Ledger();
        DailyTokenBudget budget = new DailyTokenBudget(1000, new ResilienceTest.MutableClock(), ledger);
        boolean stillInterrupted;
        try {
            Thread.currentThread().interrupt();
            budget.record(5);
        } finally {
            stillInterrupted = Thread.interrupted();
        }

        assertThat(ledger.interruptedDuringWrite).as("the database is not usable on an interrupted thread").isFalse();
        assertThat(stillInterrupted).isTrue();
        assertThat(budget.used()).isEqualTo(5);
    }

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
