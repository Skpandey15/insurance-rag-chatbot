package com.example.ragchat.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.ragchat.ingest.IndexStatus;
import com.example.ragchat.chat.ChatService;
import com.example.ragchat.config.LimitsProperties;
import com.example.ragchat.llm.CircuitBreaker;
import com.example.ragchat.llm.DailyTokenBudget;
import com.example.ragchat.llm.ExtractiveLlmClient;
import com.example.ragchat.llm.ResilientLlmClient;
import com.example.ragchat.web.ChatAdmission;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import com.example.ragchat.ops.ServiceMode;
import com.example.ragchat.ops.ServiceModeSwitch;

class ServiceMetricsTest {

    private final MeterRegistry registry = new SimpleMeterRegistry();
    private final ChatService chat = mock(ChatService.class);

    /** A clock the test can move. */
    private static final class TestClock extends Clock {
        final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-21T10:00:00Z"));
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    }

    private static ChatAdmission admission(int limit, long waitMillis) {
        return new ChatAdmission(new LimitsProperties(30, 10, false, true, 100, 8, 1500, 0, limit, (int) waitMillis, 1, 65536));
    }

    private double gauge(String name) {
        return registry.get(name).gauge().value();
    }

    private double counter(String name) {
        return registry.get(name).functionCounter().count();
    }

    private static ServiceModeSwitch normal() {
        ServiceModeSwitch mode = org.mockito.Mockito.mock(ServiceModeSwitch.class);
        org.mockito.Mockito.when(mode.current()).thenReturn(ServiceMode.NORMAL);
        return mode;
    }

    @Test
    void admissionMetersFollowTheGate() {
        ChatAdmission admission = admission(2, 0);
        new ServiceMetrics(registry, admission, chat, new ExtractiveLlmClient(), normal(), new IndexStatus()).afterSingletonsInstantiated();

        assertThat(gauge("rag.admission.limit")).isEqualTo(2);
        assertThat(gauge("rag.admission.in_flight")).isZero();

        var first = admission.tryAdmit().orElseThrow();
        var second = admission.tryAdmit().orElseThrow();
        assertThat(gauge("rag.admission.in_flight")).isEqualTo(2);
        assertThat(counter("rag.admission.admitted")).isEqualTo(2);

        assertThat(admission.tryAdmit()).isEmpty();           // a third caller is refused
        assertThat(counter("rag.admission.shed")).isEqualTo(1);
        assertThat(counter("rag.admission.admitted")).isEqualTo(2);   // a refusal is not an admission

        first.release();
        assertThat(gauge("rag.admission.in_flight")).isEqualTo(1);
        second.release();
        assertThat(gauge("rag.admission.in_flight")).isZero();
    }

    @Test
    void unstoredTurnsAreReadFromTheChatService() {
        when(chat.turnsNotStored()).thenReturn(0L, 3L);
        new ServiceMetrics(registry, admission(8, 0), chat, new ExtractiveLlmClient(), normal(), new IndexStatus()).afterSingletonsInstantiated();
        assertThat(counter("rag.chat.turns_not_stored")).isZero();
        assertThat(counter("rag.chat.turns_not_stored")).isEqualTo(3);
    }

    @Test
    void breakerAndTokenBudgetMetersAppearOnlyWhenTheClientIsTheResilientOne() {
        new ServiceMetrics(registry, admission(8, 0), chat, new ExtractiveLlmClient(), normal(), new IndexStatus()).afterSingletonsInstantiated();
        assertThat(registry.find("rag.llm.breaker.open").gauge()).isNull();   // search mode only: nothing to report

        TestClock clock = new TestClock();
        CircuitBreaker breaker = new CircuitBreaker(2, Duration.ofSeconds(30), clock);
        DailyTokenBudget budget = new DailyTokenBudget(1000, clock);
        var llm = new ResilientLlmClient(new ExtractiveLlmClient(), new ExtractiveLlmClient(), breaker, 0, 0, budget);
        MeterRegistry r2 = new SimpleMeterRegistry();
        new ServiceMetrics(r2, admission(8, 0), chat, llm, normal(), new IndexStatus()).afterSingletonsInstantiated();

        assertThat(r2.get("rag.llm.breaker.open").gauge().value()).isZero();
        breaker.recordFailure();
        breaker.recordFailure();                                              // threshold reached: open
        assertThat(r2.get("rag.llm.breaker.open").gauge().value()).isEqualTo(1);
        clock.now.set(clock.now.get().plusSeconds(31));                       // the open period is over
        assertThat(r2.get("rag.llm.breaker.open").gauge().value()).isZero();

        assertThat(r2.get("rag.llm.daily_tokens.limit").gauge().value()).isEqualTo(1000);
        assertThat(r2.get("rag.llm.daily_tokens.used").gauge().value()).isZero();
        budget.record(300);
        assertThat(r2.get("rag.llm.daily_tokens.used").gauge().value()).isEqualTo(300);
    }

    @Test
    void noBudgetReportsZeroLimitAndZeroUsed() {
        var llm = new ResilientLlmClient(new ExtractiveLlmClient(), new ExtractiveLlmClient(),
                new CircuitBreaker(2, Duration.ofSeconds(30), Clock.systemUTC()));
        new ServiceMetrics(registry, admission(8, 0), chat, llm, normal(), new IndexStatus()).afterSingletonsInstantiated();
        assertThat(gauge("rag.llm.daily_tokens.limit")).isZero();
        assertThat(gauge("rag.llm.daily_tokens.used")).isZero();
    }

    @Test
    void theAdmissionGaugesStillReadTheGateAfterGarbageCollection() throws Exception {
        // Sourcery feared that gauges built from a lambda go NaN after a collection. In Micrometer 1.18 they do not (the Supplier form is held
        // strongly), and this test pins that: it would fail on a Micrometer that changed it, or on a gauge written in the weak form.
        ChatAdmission admission = admission(2, 0);
        new ServiceMetrics(registry, admission, chat, new ExtractiveLlmClient(), normal(), new IndexStatus()).afterSingletonsInstantiated();
        var held = admission.tryAdmit().orElseThrow();
        // Control: a gauge on an object nothing else holds, which Micrometer holds weakly. If the collector does not clear it in 20 tries the
        // test cannot tell anything and is skipped rather than passing on nothing.
        io.micrometer.core.instrument.Gauge.builder("control.weak", new Object(), o -> 1).register(registry);
        boolean collected = false;
        for (int i = 0; i < 20 && !collected; i++) {
            System.gc();
            Thread.sleep(25);
            collected = Double.isNaN(gauge("control.weak"));
        }
        org.junit.jupiter.api.Assumptions.assumeTrue(collected, "the garbage collector did not clear the control gauge; nothing can be concluded");

        assertThat(gauge("rag.admission.limit")).isEqualTo(2);
        assertThat(gauge("rag.admission.in_flight")).isEqualTo(1);
        assertThat(gauge("rag.admission.waiting")).isZero();
        held.release();
    }

    @Test
    void inFlightIsReportedEvenWhenThereIsNoLimit() {
        ChatAdmission admission = admission(0, 0);
        new ServiceMetrics(registry, admission, chat, new ExtractiveLlmClient(), normal(), new IndexStatus()).afterSingletonsInstantiated();
        var one = admission.tryAdmit().orElseThrow();
        var two = admission.tryAdmit().orElseThrow();

        assertThat(gauge("rag.admission.limit")).isZero();
        assertThat(gauge("rag.admission.in_flight")).isEqualTo(2);
        one.release();
        two.release();
        assertThat(gauge("rag.admission.in_flight")).isZero();
    }
}
