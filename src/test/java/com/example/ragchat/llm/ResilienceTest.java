package com.example.ragchat.llm;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.store.RetrievedChunk;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ResilienceTest {

    /** A clock the test can move forward. */
    static class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    @Test
    void breakerOpensAfterThresholdThenAllowsOneTrialAfterTheWindow() {
        MutableClock clock = new MutableClock();
        CircuitBreaker breaker = new CircuitBreaker(3, Duration.ofSeconds(30), clock);

        breaker.recordFailure();
        breaker.recordFailure();
        assertThat(breaker.allowRequest()).isTrue();
        breaker.recordFailure();
        assertThat(breaker.allowRequest()).isFalse();

        clock.advance(Duration.ofSeconds(31));
        assertThat(breaker.allowRequest()).isTrue();  // half-open trial
        breaker.recordFailure();                        // trial fails: re-open immediately
        assertThat(breaker.allowRequest()).isFalse();

        clock.advance(Duration.ofSeconds(31));
        breaker.recordSuccess();                        // trial succeeds: closed again
        assertThat(breaker.allowRequest()).isTrue();
    }

    private static LlmRequest request() {
        RetrievedChunk c = new RetrievedChunk(1, "doc", "Title", "Auto > Collision", "Collision pays for crashes.", "auto", "CA", 0.8, 0);
        return new LlmRequest("sys", List.of(), "q", List.of(c));
    }

    @Test
    void fallsBackToSearchModeWhenThePrimaryFails() {
        LlmClient failing = new LlmClient() {
            public LlmResult generate(LlmRequest r, java.util.function.Consumer<String> t) { throw new IllegalStateException("boom"); }
            public String name() { return "failing"; }
        };
        ResilientLlmClient client = new ResilientLlmClient(failing, new ExtractiveLlmClient(),
                new CircuitBreaker(3, Duration.ofSeconds(30), Clock.systemUTC()));
        StringBuilder streamed = new StringBuilder();

        LlmResult result = client.generate(request(), streamed::append);

        assertThat(result.degraded()).isTrue();
        assertThat(result.text()).contains("Collision pays for crashes.").contains("[1]");
        assertThat(streamed.toString()).isEqualTo(result.text());
    }

    @Test
    void doesNotCallThePrimaryWhileTheBreakerIsOpen() {
        AtomicInteger calls = new AtomicInteger();
        LlmClient failing = new LlmClient() {
            public LlmResult generate(LlmRequest r, java.util.function.Consumer<String> t) { calls.incrementAndGet(); throw new IllegalStateException("boom"); }
            public String name() { return "failing"; }
        };
        MutableClock clock = new MutableClock();
        ResilientLlmClient client = new ResilientLlmClient(failing, new ExtractiveLlmClient(),
                new CircuitBreaker(2, Duration.ofSeconds(30), clock));

        client.generate(request(), t -> {});
        client.generate(request(), t -> {});   // second failure opens the breaker
        client.generate(request(), t -> {});   // breaker open: primary must not be called
        assertThat(calls.get()).isEqualTo(2);

        clock.advance(Duration.ofSeconds(31));
        client.generate(request(), t -> {});   // trial call allowed again
        assertThat(calls.get()).isEqualTo(3);
    }
}
