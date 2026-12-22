package com.example.ragchat.llm;

import java.time.Clock;
import java.time.LocalDate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A cap on how many tokens (input + output) the Claude calls may use per UTC day. Once it is spent, the service
 * answers in search mode until the next day, so a runaway client or a bug cannot run the bill up without limit.
 *
 * <p>With a {@link TokenLedger} the count is shared by all instances and survives restarts. Each instance also keeps its own
 * tally, and uses that when the ledger cannot be reached, so a database fault does not open the budget completely.
 *
 * <p>The check is made before a call and the spend recorded after it, so calls already in flight can overshoot the cap by
 * what they use. The Console spending limit is the hard stop; this is the soft one that keeps the service answering.
 */
public class DailyTokenBudget {

    private static final Logger log = LoggerFactory.getLogger(DailyTokenBudget.class);

    private final long limit;
    private final Clock clock;
    private final TokenLedger ledger;   // null = this instance only
    private LocalDate day;
    private long used;                  // by this instance, today

    /** @param limit tokens per UTC day; 0 or less means unlimited */
    public DailyTokenBudget(long limit, Clock clock) {
        this(limit, clock, null);
    }

    public DailyTokenBudget(long limit, Clock clock, TokenLedger ledger) {
        this.limit = limit;
        this.clock = clock;
        this.ledger = ledger;
        this.day = LocalDate.now(clock);
    }

    /** The budget in tokens per UTC day; 0 means unlimited. */
    public long limit() {
        return Math.max(0, limit);
    }

    public boolean hasRoom() {
        return limit <= 0 || used() < limit;
    }

    public void record(long tokens) {
        long spent = Math.max(0, tokens);
        LocalDate today = addLocally(spent);
        if (ledger == null || spent == 0) {
            return;
        }
        // The spend may be recorded on a thread the request deadline has just interrupted, and an interrupted thread cannot use
        // the database. The tokens are billed all the same, so set the flag aside for this one write and put it back.
        boolean interrupted = Thread.interrupted();
        try {
            ledger.add(today, spent);
        } catch (RuntimeException e) {
            log.warn("Could not add {} tokens to the shared daily total (counted on this instance only): {}", spent, e.toString());
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Tokens spent today: the shared total, or this instance's own when that is larger or the ledger cannot be read. */
    public long used() {
        LocalDate today = addLocally(0);
        long mine;
        synchronized (this) {
            mine = used;
        }
        if (ledger == null) {
            return mine;
        }
        try {
            return Math.max(mine, ledger.total(today));
        } catch (RuntimeException e) {
            log.warn("Could not read the shared daily token total (using this instance's own): {}", e.toString());
            return mine;
        }
    }

    /** Rolls over at midnight UTC, adds to this instance's tally and returns the day it counted towards. */
    private synchronized LocalDate addLocally(long tokens) {
        LocalDate today = LocalDate.now(clock);
        if (!today.equals(day)) {
            day = today;
            used = 0;
        }
        used += tokens;
        return today;
    }
}
