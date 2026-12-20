package com.example.ragchat.llm;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Minimal circuit breaker. After {@code failureThreshold} consecutive failures it OPENS for {@code openFor}:
 * calls fail fast (no waiting on a dead dependency). After that window one trial call is allowed
 * ("half-open"); success closes the breaker, another failure re-opens it.
 */
public class CircuitBreaker {

    private final int failureThreshold;
    private final Duration openFor;
    private final Clock clock;

    private int consecutiveFailures;
    private Instant openUntil = Instant.MIN;

    public CircuitBreaker(int failureThreshold, Duration openFor, Clock clock) {
        this.failureThreshold = failureThreshold;
        this.openFor = openFor;
        this.clock = clock;
    }

    /** True if a call may be attempted (closed, or the open window has elapsed). */
    public synchronized boolean allowRequest() {
        return !clock.instant().isBefore(openUntil);
    }

    public synchronized void recordSuccess() {
        consecutiveFailures = 0;
        openUntil = Instant.MIN;
    }

    public synchronized void recordFailure() {
        consecutiveFailures++;
        if (consecutiveFailures >= failureThreshold) {
            openUntil = clock.instant().plus(openFor);
            consecutiveFailures = failureThreshold - 1; // a single failed trial re-opens it
        }
    }

    public synchronized boolean isOpen() {
        return clock.instant().isBefore(openUntil);
    }
}
