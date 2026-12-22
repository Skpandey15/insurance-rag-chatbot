package com.example.ragchat.llm;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Wraps the real LLM with a circuit breaker, a concurrency limit, a daily token budget and a fallback
 * (design doc, section 6.2).
 *
 * <p>The customer gets the search-mode answer instead of an error when: the primary fails, the breaker is open,
 * the day's token budget is spent, or too many calls are already in flight. A request turned away by the limit or
 * the budget never reaches Claude, so it cannot count as a failure and cannot open the breaker for everyone else.
 * If the primary already streamed part of an answer before failing, we say so rather than silently splicing text.
 */
public class ResilientLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(ResilientLlmClient.class);
    private static final long WARN_EVERY_MILLIS = 60_000;

    private final LlmClient primary;
    private final LlmClient fallback;
    private final CircuitBreaker breaker;
    private final Semaphore slots;        // null = no limit
    private final int maxConcurrent;
    private final long queueWaitMillis;
    private final DailyTokenBudget budget; // null = no budget
    private final BooleanSupplier allowed;  // false while an operator has switched model calls off
    private final AtomicLong lastWarn = new AtomicLong(0);

    public ResilientLlmClient(LlmClient primary, LlmClient fallback, CircuitBreaker breaker) {
        this(primary, fallback, breaker, 0, 0, null);
    }

    /**
     * @param maxConcurrent   most primary calls in flight at once; 0 or less = no limit
     * @param queueWaitMillis how long an extra request waits for a free slot before falling back
     * @param budget          daily token budget, or null for none
     */
    public ResilientLlmClient(
            LlmClient primary,
            LlmClient fallback,
            CircuitBreaker breaker,
            int maxConcurrent,
            long queueWaitMillis,
            DailyTokenBudget budget) {
        this(primary, fallback, breaker, maxConcurrent, queueWaitMillis, budget, () -> true);
    }

    /** @param allowed asked before every request; false sends it to search mode without touching the model */
    public ResilientLlmClient(
            LlmClient primary,
            LlmClient fallback,
            CircuitBreaker breaker,
            int maxConcurrent,
            long queueWaitMillis,
            DailyTokenBudget budget,
            BooleanSupplier allowed) {
        this.allowed = allowed;
        this.primary = primary;
        this.fallback = fallback;
        this.breaker = breaker;
        this.maxConcurrent = maxConcurrent;
        this.slots = maxConcurrent > 0 ? new Semaphore(maxConcurrent) : null;
        this.queueWaitMillis = Math.max(0, queueWaitMillis);
        this.budget = budget;
    }

    /** True while the circuit breaker is open (answers come from search mode); for the metrics. */
    public boolean breakerOpen() {
        return breaker.isOpen();
    }

    /** Calls to the model in flight on this instance (0 when they are not limited); for the metrics. */
    public int callsInFlight() {
        return slots == null ? 0 : maxConcurrent - slots.availablePermits();
    }

    /** Tokens spent today against the daily budget, or 0 when there is no budget; for the metrics. */
    public long tokensUsedToday() {
        return budget == null ? 0 : budget.used();
    }

    /** The daily token budget, or 0 when there is none; for the metrics. */
    public long tokenBudget() {
        return budget == null ? 0 : budget.limit();
    }

    @Override
    public LlmResult generate(LlmRequest request, Consumer<String> onToken) {
        if (!allowed.getAsBoolean()) {
            return fallback.generate(request, onToken).asDegraded();
        }
        if (breaker.isOpen()) {
            warnThrottled("Circuit breaker open; serving search mode without calling the LLM");
            return fallback.generate(request, onToken).asDegraded();
        }
        if (budget != null && !budget.hasRoom()) {
            warnThrottled("Daily token budget spent; serving search mode until the next UTC day");
            return fallback.generate(request, onToken).asDegraded();
        }
        request.beforeRemoteCall().run();   // from here the request waits, it does not compute
        if (!acquireSlot()) {
            warnThrottled("Too many Claude calls in flight; serving search mode for this request");
            return fallback.generate(request, onToken).asDegraded();
        }
        try {
            // Asked only now, with a slot in hand: when half open this hands out the single trial, which must be used.
            if (!breaker.allowRequest()) {
                return fallback.generate(request, onToken).asDegraded();
            }
            AtomicBoolean streamedAnything = new AtomicBoolean(false);
            try {
                LlmResult result = primary.generate(request, tok -> {
                    streamedAnything.set(true);
                    onToken.accept(tok);
                });
                breaker.recordSuccess();
                if (budget != null) {
                    budget.record(result.inputTokens() + result.outputTokens());
                }
                return result;
            } catch (RuntimeException e) {
                if (budget != null && e instanceof InterruptedStreamException partial) {
                    budget.record(partial.tokens());   // billed even though no answer came of it
                }
                if (wasInterrupted(e)) {
                    breaker.recordAbandoned();
                    // The request deadline cancelled this call (RequestDeadline interrupts the worker). That is not Claude
                    // failing: do not count it against the breaker, and do not build a search-mode answer for a caller who
                    // has already been told to try again.
                    log.debug("Claude call cancelled by the request deadline");
                    throw e;
                }
                breaker.recordFailure();
                log.warn("Primary LLM failed ({}); falling back to search mode", e.toString());
                if (streamedAnything.get()) {
                    onToken.accept("\n\n(The answer was interrupted. Here are the relevant source passages instead.)\n\n");
                }
            }
        } finally {
            releaseSlot();
        }
        return fallback.generate(request, onToken).asDegraded();
    }

    /**
     * True when the thread was interrupted, or the failure was caused by an interrupt (the driver may clear the flag).
     * A network timeout is also an {@link java.io.InterruptedIOException} in Java, but it is Claude being slow, not us
     * cancelling: it must fall back and count against the breaker.
     */
    private static boolean wasInterrupted(Throwable e) {
        if (Thread.currentThread().isInterrupted()) {
            return true;
        }
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof InterruptedException
                    || (t instanceof java.io.InterruptedIOException io && !isTimeout(io))
                    || t instanceof java.nio.channels.ClosedByInterruptException) {
                return true;
            }
        }
        return false;
    }

    /** The JDK's socket timeout, and the two messages OkHttp and Okio use for their own. */
    private static boolean isTimeout(java.io.InterruptedIOException e) {
        return e instanceof java.net.SocketTimeoutException
                || "timeout".equals(e.getMessage())
                || "deadline reached".equals(e.getMessage());
    }

    private boolean acquireSlot() {
        if (slots == null) {
            return true;
        }
        try {
            return slots.tryAcquire(queueWaitMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void releaseSlot() {
        if (slots != null) {
            slots.release();
        }
    }

    /** One warning a minute is enough; a flood of throttled requests must not also flood the log. */
    private void warnThrottled(String message) {
        long now = System.currentTimeMillis();
        long last = lastWarn.get();
        if (now - last >= WARN_EVERY_MILLIS && lastWarn.compareAndSet(last, now)) {
            log.warn(message);
        }
    }

    @Override
    public String name() {
        return primary.name() + " (with search-mode fallback)";
    }
}
