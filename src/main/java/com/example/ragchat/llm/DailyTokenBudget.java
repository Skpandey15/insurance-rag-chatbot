package com.example.ragchat.llm;

import java.time.Clock;
import java.time.LocalDate;

/**
 * A cap on how many tokens (input + output) the Claude calls may use per UTC day. Once it is spent, the service
 * answers in search mode until the next day, so a runaway client or a bug cannot run the bill up without limit.
 *
 * <p>Per instance and in memory: a restart resets it, and N replicas can spend up to N times the limit. The
 * Console spending limit is the hard stop; this is the soft one that keeps the service answering.
 */
public class DailyTokenBudget {

    private final long limit;
    private final Clock clock;
    private LocalDate day;
    private long used;

    /** @param limit tokens per UTC day; 0 or less means unlimited */
    public DailyTokenBudget(long limit, Clock clock) {
        this.limit = limit;
        this.clock = clock;
        this.day = LocalDate.now(clock);
    }

    /** The budget in tokens per UTC day; 0 means unlimited. */
    public long limit() {
        return Math.max(0, limit);
    }

    public synchronized boolean hasRoom() {
        rollOver();
        return limit <= 0 || used < limit;
    }

    public synchronized void record(long tokens) {
        rollOver();
        used += Math.max(0, tokens);
    }

    public synchronized long used() {
        rollOver();
        return used;
    }

    private void rollOver() {
        LocalDate today = LocalDate.now(clock);
        if (!today.equals(day)) {
            day = today;
            used = 0;
        }
    }
}
