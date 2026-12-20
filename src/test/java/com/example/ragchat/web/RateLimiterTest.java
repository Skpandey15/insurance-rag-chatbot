package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class RateLimiterTest {

    private static final long SECOND = 1_000_000_000L;

    @Test
    void aBurstIsAllowedThenTheClientIsTurnedAwayWithAWaitTime() {
        AtomicLong now = new AtomicLong(0);
        RateLimiter limiter = new RateLimiter(60, 3, now::get); // 1 request a second, burst of 3

        assertThat(limiter.tryAcquire("a")).isZero();
        assertThat(limiter.tryAcquire("a")).isZero();
        assertThat(limiter.tryAcquire("a")).isZero();
        assertThat(limiter.tryAcquire("a")).isPositive();   // fourth in the same instant
    }

    @Test
    void tokensComeBackAtTheSustainedRate() {
        AtomicLong now = new AtomicLong(0);
        RateLimiter limiter = new RateLimiter(60, 2, now::get);
        limiter.tryAcquire("a");
        limiter.tryAcquire("a");
        assertThat(limiter.tryAcquire("a")).isPositive();

        now.addAndGet(SECOND + 1);                            // one second later: one token is back
        assertThat(limiter.tryAcquire("a")).isZero();
        assertThat(limiter.tryAcquire("a")).isPositive();
    }

    @Test
    void clientsDoNotShareABucket() {
        AtomicLong now = new AtomicLong(0);
        RateLimiter limiter = new RateLimiter(60, 1, now::get);
        assertThat(limiter.tryAcquire("a")).isZero();
        assertThat(limiter.tryAcquire("a")).isPositive();
        assertThat(limiter.tryAcquire("b")).isZero();
    }

    @Test
    void zeroMeansOff() {
        RateLimiter limiter = new RateLimiter(0, 1, () -> 0);
        for (int i = 0; i < 1000; i++) {
            assertThat(limiter.tryAcquire("a")).isZero();
        }
    }

    @Test
    void memoryStaysBoundedWhenManyDifferentClientsAppear() {
        AtomicLong now = new AtomicLong(0);
        RateLimiter limiter = new RateLimiter(60, 1, now::get);
        for (int i = 0; i < RateLimiter.MAX_KEYS + 500; i++) {
            limiter.tryAcquire("client-" + i);
        }
        assertThat(limiter.trackedClients()).isLessThanOrEqualTo(RateLimiter.MAX_KEYS + 1); // +1: the shared overflow bucket
    }
}
