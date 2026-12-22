package com.example.ragchat.llm;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.store.RetrievedChunk;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class LlmLimitsTest {

    private static LlmRequest request() {
        RetrievedChunk c = new RetrievedChunk(1, "doc", "Title", "Auto > Collision", "Collision pays for crashes.", "auto", "CA", 0.8, 0);
        return new LlmRequest("sys", List.of(), "q", List.of(c));
    }

    private static CircuitBreaker breaker() {
        return new CircuitBreaker(2, Duration.ofSeconds(30), Clock.systemUTC());
    }

    /** A primary that answers with fixed token counts and counts its calls. */
    private static class Counting implements LlmClient {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public LlmResult generate(LlmRequest r, Consumer<String> t) {
            calls.incrementAndGet();
            return new LlmResult("answer [1]", "fake", 700, 300, false, false);
        }

        @Override
        public String name() { return "counting"; }
    }

    @Test
    void onceTheDailyBudgetIsSpentClaudeIsNotCalledAndTheCustomerGetsSearchMode() {
        Counting primary = new Counting();
        DailyTokenBudget budget = new DailyTokenBudget(1500, Clock.systemUTC());
        ResilientLlmClient client = new ResilientLlmClient(primary, new ExtractiveLlmClient(), breaker(), 0, 0, budget);

        assertThat(client.generate(request(), t -> {}).degraded()).isFalse(); // 1,000 tokens used
        assertThat(client.generate(request(), t -> {}).degraded()).isFalse(); // 2,000 used: now over
        LlmResult third = client.generate(request(), t -> {});

        assertThat(third.degraded()).isTrue();
        assertThat(third.text()).contains("Collision pays for crashes.");
        assertThat(primary.calls.get()).isEqualTo(2);
    }

    @Test
    void whenAllSlotsAreBusyAnExtraRequestGetsSearchModeAndTheBreakerIsNotTouched() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        LlmClient slow = new LlmClient() {
            public LlmResult generate(LlmRequest r, Consumer<String> t) {
                inside.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new LlmResult("slow answer [1]", "fake", 10, 10, false, false);
            }
            public String name() { return "slow"; }
        };
        CircuitBreaker breaker = breaker();
        ResilientLlmClient client = new ResilientLlmClient(slow, new ExtractiveLlmClient(), breaker, 1, 50, null);

        Thread first = Thread.ofVirtual().start(() -> client.generate(request(), t -> {}));
        assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();

        LlmResult second = client.generate(request(), t -> {});   // the only slot is taken; waits 50 ms, then falls back
        assertThat(second.degraded()).isTrue();
        assertThat(breaker.isOpen()).isFalse();                    // turning a request away is not a failure

        release.countDown();
        first.join(5000);
        LlmResult third = client.generate(request(), t -> {});     // slot is free again
        assertThat(third.degraded()).isFalse();
    }

    @Test
    void whileSwitchedOffNothingReachesTheModelAndSwitchingBackOnNeedsNoRestart() {
        Counting primary = new Counting();
        java.util.concurrent.atomic.AtomicBoolean on = new java.util.concurrent.atomic.AtomicBoolean(false);
        ResilientLlmClient client = new ResilientLlmClient(primary, new ExtractiveLlmClient(), breaker(), 0, 0, null, on::get);

        assertThat(client.generate(request(), t -> {}).degraded()).isTrue();
        assertThat(primary.calls.get()).isZero();

        on.set(true);
        assertThat(client.generate(request(), t -> {}).degraded()).isFalse();
        assertThat(primary.calls.get()).isEqualTo(1);
    }

    @Test
    void aFailingCallStillReleasesItsSlot() {
        LlmClient failing = new LlmClient() {
            public LlmResult generate(LlmRequest r, Consumer<String> t) { throw new IllegalStateException("boom"); }
            public String name() { return "failing"; }
        };
        ResilientLlmClient client = new ResilientLlmClient(
                failing, new ExtractiveLlmClient(), new CircuitBreaker(100, Duration.ofSeconds(30), Clock.systemUTC()), 1, 10, null);
        for (int i = 0; i < 5; i++) {
            assertThat(client.generate(request(), t -> {}).degraded()).isTrue(); // would hang or reject if the slot leaked
        }
    }
}
