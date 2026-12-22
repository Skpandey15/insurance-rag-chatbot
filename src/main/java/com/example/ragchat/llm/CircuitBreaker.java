package com.example.ragchat.llm;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Minimal circuit breaker. After {@code failureThreshold} consecutive failures it OPENS for {@code openFor}:
 * calls fail fast (no waiting on a dead dependency). After that window ONE trial call is allowed
 * ("half-open") and everyone else is still turned away until it reports; success closes the breaker, another failure
 * re-opens it. A trial that never reports does not block the breaker for ever: its turn lapses after {@code openFor}.
 */
public class CircuitBreaker {

    private final int failureThreshold;
    private final Duration openFor;
    private final Clock clock;

    private int consecutiveFailures;
    private Instant openUntil = Instant.MIN;
    private Instant trialUntil = Instant.MIN;   // while half open: a trial is out until this moment

    public CircuitBreaker(int failureThreshold, Duration openFor, Clock clock) {
        this.failureThreshold = failureThreshold;
        this.openFor = openFor;
        this.clock = clock;
    }

    /**
     * True if this caller may attempt a call: the breaker is closed, or the open window has elapsed and no other trial is
     * out. A caller that gets true while half open must report with {@link #recordSuccess}, {@link #recordFailure} or
     * {@link #recordAbandoned}.
     */
    public synchronized boolean allowRequest() {
        Instant now = clock.instant();
        if (openUntil.equals(Instant.MIN)) {
            return true;
        }
        if (now.isBefore(openUntil) || now.isBefore(trialUntil)) {
            return false;
        }
        trialUntil = now.plus(openFor);
        return true;
    }

    /** The call was given up for our own reasons: it says nothing about the dependency, so another caller may try. */
    public synchronized void recordAbandoned() {
        trialUntil = Instant.MIN;
    }

    public synchronized void recordSuccess() {
        consecutiveFailures = 0;
        openUntil = Instant.MIN;
        trialUntil = Instant.MIN;
    }

    public synchronized void recordFailure() {
        consecutiveFailures++;
        if (consecutiveFailures >= failureThreshold) {
            openUntil = clock.instant().plus(openFor);
            trialUntil = Instant.MIN;
            consecutiveFailures = failureThreshold - 1; // a single failed trial re-opens it
        }
    }

    public synchronized boolean isOpen() {
        return clock.instant().isBefore(openUntil);
    }
}
