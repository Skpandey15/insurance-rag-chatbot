package com.example.ragchat.chat;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ChatMetricsTest {

    private final MeterRegistry registry = new SimpleMeterRegistry();
    private final ChatMetrics metrics = new ChatMetrics(registry);

    private static ChatResult result(String decision, boolean degraded, boolean handoff, String model, long ms, long in, long out,
            boolean stored) {
        return new ChatResult("c", "m", "a", List.of(), handoff, degraded, true, 0.7, decision, model, ms, in, out, stored);
    }

    private double count(String name, String... tags) {
        var c = registry.find(name).tags(tags).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void countsTurnsByDecisionDegradedAndHandoff() {
        metrics.answered(result("ANSWER", false, false, "claude-x", 400, 100, 50, true));
        metrics.answered(result("ANSWER", false, false, "claude-x", 500, 100, 50, true));
        metrics.answered(result("ANSWER", true, false, "extractive", 20, 0, 0, true));   // Claude failed: search mode
        metrics.answered(result("NO_ANSWER", false, true, "none", 10, 0, 0, true));
        metrics.answered(result("INJECTION", false, false, "none", 5, 0, 0, true));

        assertThat(count("rag.chat.answers", "decision", "ANSWER", "degraded", "false")).isEqualTo(2);
        assertThat(count("rag.chat.answers", "decision", "ANSWER", "degraded", "true")).isEqualTo(1);   // the degraded rate's numerator
        assertThat(count("rag.chat.answers", "decision", "NO_ANSWER", "handoff", "true")).isEqualTo(1);
        assertThat(count("rag.chat.answers", "decision", "INJECTION")).isEqualTo(1);
    }

    @Test
    void recordsLatencyPerDecision() {
        metrics.answered(result("ANSWER", false, false, "claude-x", 400, 0, 0, true));
        metrics.answered(result("ANSWER", false, false, "claude-x", 600, 0, 0, true));
        var t = registry.find("rag.chat.latency").tag("decision", "ANSWER").timer();
        assertThat(t.count()).isEqualTo(2);
        assertThat(t.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS)).isEqualTo(1000);
    }

    @Test
    void latencyAndFirstTokenPublishBucketsSoTheMonitoringSystemCanComputeP95() {
        PrometheusMeterRegistry prom = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        ChatMetrics m = new ChatMetrics(prom);
        m.answered(result("ANSWER", false, false, "claude-x", 400, 0, 0, true));
        m.firstToken(250_000_000L);
        String scrape = prom.scrape();
        assertThat(scrape).contains("rag_chat_latency_seconds_bucket{decision=\"ANSWER\",le=");
        assertThat(scrape).contains("rag_chat_first_token_seconds_bucket");
        assertThat(scrape).contains("rag_chat_answers_total");
    }

    @Test
    void tokensAreCountedByDirectionAndModelAndOnlyWhenThereAreSome() {
        metrics.answered(result("ANSWER", false, false, "claude-x", 1, 120, 30, true));
        metrics.answered(result("ANSWER", false, false, "claude-x", 1, 80, 20, true));
        metrics.answered(result("ANSWER", true, false, "extractive", 1, 0, 0, true));
        assertThat(count("rag.llm.tokens", "direction", "input", "model", "claude-x")).isEqualTo(200);
        assertThat(count("rag.llm.tokens", "direction", "output", "model", "claude-x")).isEqualTo(50);
        assertThat(registry.find("rag.llm.tokens").tag("model", "extractive").counters()).isEmpty();
    }

    @Test
    void anAnswerThatCouldNotBeStoredIsCounted() {
        metrics.answered(result("ANSWER", false, false, "claude-x", 1, 0, 0, true));
        assertThat(count("rag.chat.unstored_answers")).isZero();
        metrics.answered(result("ANSWER", false, false, "claude-x", 1, 0, 0, false));
        assertThat(count("rag.chat.unstored_answers")).isEqualTo(1);
    }

    @Test
    void tagValuesComeFromAClosedSetSoTheNumberOfSeriesCannotGrowWithTraffic() {
        for (int i = 0; i < 500; i++) {
            // a decision or model name that is not one of ours (or is not a plain name) must be folded, never used as a tag
            metrics.answered(result(UUID.randomUUID().toString(), false, false, "model with spaces and \"quotes\" " + i, 1, 5, 5, true));
        }
        assertThat(count("rag.chat.answers", "decision", "OTHER")).isEqualTo(500);
        assertThat(count("rag.llm.tokens", "direction", "input", "model", "other")).isEqualTo(2500);
        assertThat(registry.getMeters().size()).isLessThan(15);
        metrics.answered(result(null, false, false, null, 1, 5, 5, true));   // missing values must not throw either
        assertThat(count("rag.chat.answers", "decision", "OTHER")).isEqualTo(501);
    }

    @Test
    void ratingsAreCountedUpAndDown() {
        metrics.feedback(1);
        metrics.feedback(-1);
        metrics.feedback(-1);
        assertThat(count("rag.feedback", "rating", "up")).isEqualTo(1);
        assertThat(count("rag.feedback", "rating", "down")).isEqualTo(2);   // the thumbs-down rate = down / (up + down)
    }

    @Test
    void firstTokenTimeIsRecordedAndNegativeValuesAreClamped() {
        metrics.firstToken(300_000_000L);
        metrics.firstToken(-5);
        var t = registry.find("rag.chat.first_token").timer();
        assertThat(t.count()).isEqualTo(2);
        assertThat(t.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS)).isEqualTo(300);
    }

    @Test
    void deadlineStopsAreCountedPerEndpointFromAClosedSet() {
        ChatMetrics metrics = new ChatMetrics(registry);
        metrics.deadlineExceeded("stream");
        metrics.deadlineExceeded("sync");
        metrics.deadlineExceeded("sync");
        metrics.deadlineExceeded("anything a caller could make up");   // never becomes a tag value

        assertThat(count("rag.chat.deadline_exceeded", "endpoint", "sync")).isEqualTo(2);
        assertThat(count("rag.chat.deadline_exceeded", "endpoint", "stream")).isEqualTo(2);
        assertThat(registry.find("rag.chat.deadline_exceeded").counters()).hasSize(2);
    }

    @Test
    void startUpGivesPrometheusAZeroToCountTheFirstEventFrom() {
        var fresh = new io.micrometer.prometheusmetrics.PrometheusMeterRegistry(io.micrometer.prometheusmetrics.PrometheusConfig.DEFAULT);
        new ChatMetrics(fresh).startAtZero();
        assertThat(fresh.scrape()).contains(
                "rag_chat_answers_total{decision=\"ANSWER\",degraded=\"false\",handoff=\"false\"} 0.0",
                "rag_chat_answers_total{decision=\"HANDOFF\",degraded=\"true\",handoff=\"true\"} 0.0",
                "rag_chat_deadline_exceeded_total{endpoint=\"sync\"} 0.0",
                "rag_feedback_total{rating=\"down\"} 0.0");
    }
}
