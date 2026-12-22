package com.example.ragchat.chat;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * The meters for what the README's observability step asks to see: the mix of what the service did with each question, how long
 * answers took (p95 comes from the histogram buckets, computed by the monitoring system, not in this process), the time to the
 * first streamed token, how often the answer came from search mode because Claude failed or was held back, the tokens spent, and
 * the thumbs-down rate.
 *
 * <p>Every tag value comes from a closed set (an enum name, true/false, a model name that is checked, or a fixed word), never from
 * what a customer typed, so the number of time series cannot grow with traffic.
 *
 * <p>What this does NOT cover, on purpose, so nobody reads a dashboard wrongly: {@code rag.chat.latency} is the time the service spent
 * producing a turn that completed. It leaves out the wait for an admission slot, the time before the request reached the controller
 * and the saving of the turn afterwards, and it never sees a request that was refused with 429 or stopped at its deadline. What a
 * CALLER waited, refusals and failures included, is Spring Boot's {@code http_server_requests_seconds} (by route, status and outcome;
 * given histogram buckets in application.yml); use that one for a latency objective and this one to see where the time inside went.
 * A refusal also has its own counter (rag.admission.shed, bound by ServiceMetrics), and a request stopped at its deadline has
 * {@code rag.chat.deadline_exceeded}, which also counts the streamed ones (those end as HTTP 200 with an error event, so the status
 * alone would hide them).
 *
 * <p>Tokens are counted from completed results. If Claude streams part of an answer and then fails, the tokens it used before failing
 * are not known to this class (the fallback answer reports its own, zero), so the token total can UNDERSTATE what was spent; the invoice
 * is the authority. Claude mode has not been run yet, so this has never been compared with a real bill.
 */
@Component
public class ChatMetrics {

    private static final Set<String> DECISIONS = Set.of("ANSWER", "HANDOFF", "QUOTE", "INJECTION", "NO_ANSWER");
    private static final Pattern MODEL_NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private final MeterRegistry registry;
    private final Timer firstToken;

    public ChatMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.firstToken = Timer.builder("rag.chat.first_token")
                .description("Time from the request reaching the chat endpoint to the first streamed token")
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofSeconds(60))
                .register(registry);
    }

    /** Meters that go nowhere: for code and tests that have no registry. */
    public static ChatMetrics noop() {
        return new ChatMetrics(new SimpleMeterRegistry());
    }

    /**
     * The answer, rating and deadline counters exist at zero from start-up. A series that first appears already at 1 shows no
     * increase to Prometheus, so the first question after a deploy would be missing from the dashboard. Spring calls this, not the
     * constructor: code that builds the class for itself sees only what it counted.
     */
    @PostConstruct
    void startAtZero() {
        for (String decision : DECISIONS) {
            for (boolean degraded : new boolean[] {true, false}) {
                for (boolean handoff : new boolean[] {true, false}) {
                    answers(decision, degraded, handoff);
                }
            }
        }
        deadlines("stream");
        deadlines("sync");
        ratings("up");
        ratings("down");
    }

    private Counter answers(String decision, boolean degraded, boolean handoff) {
        return Counter.builder("rag.chat.answers")
                .description("Turns answered, by decision, whether the answer came from search mode, and whether it was a hand-off")
                .tag("decision", decision)
                .tag("degraded", String.valueOf(degraded))
                .tag("handoff", String.valueOf(handoff))
                .register(registry);
    }

    private Counter deadlines(String endpoint) {
        return Counter.builder("rag.chat.deadline_exceeded")
                .description("Chat requests stopped at their deadline (streamed ones end as HTTP 200 with an error event)")
                .tag("endpoint", endpoint)
                .register(registry);
    }

    private Counter ratings(String rating) {
        return Counter.builder("rag.feedback")
                .description("Ratings given to answers")
                .tag("rating", rating)
                .register(registry);
    }

    /** One finished turn. Called once per turn that produced a result, whatever the decision. */
    public void answered(ChatResult r) {
        String decision = r.decision() != null && DECISIONS.contains(r.decision()) ? r.decision() : "OTHER";   // Set.of(...).contains(null) throws
        answers(decision, r.degraded(), r.handoff()).increment();
        Timer.builder("rag.chat.latency")
                .description("Service time of a turn that produced a result: after admission, before the turn is saved (callers' time: http_server_requests_seconds)")
                .tag("decision", decision)
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofSeconds(60))
                .register(registry)
                .record(Duration.ofMillis(Math.max(0, r.latencyMs())));
        String model = r.model() != null && MODEL_NAME.matcher(r.model()).matches() ? r.model() : "other";
        tokens("input", model, r.inputTokens());
        tokens("output", model, r.outputTokens());
        if (!r.stored()) {
            Counter.builder("rag.chat.unstored_answers")
                    .description("Answers given whose turn could not be saved")
                    .register(registry)
                    .increment();
        }
    }

    private void tokens(String direction, String model, long n) {
        if (n > 0) {
            Counter.builder("rag.llm.tokens")
                    .description("Tokens sent to and received from the language model (price them in the dashboard)")
                    .tag("direction", direction)
                    .tag("model", model)
                    .register(registry)
                    .increment(n);
        }
    }

    /** A request was stopped at its deadline; {@code endpoint} is "stream" or "sync" (a closed set). */
    public void deadlineExceeded(String endpoint) {
        deadlines("sync".equals(endpoint) ? "sync" : "stream").increment();
    }

    /** The first token of a streamed answer left for the client {@code nanos} after the request arrived. */
    public void firstToken(long nanos) {
        firstToken.record(Duration.ofNanos(Math.max(0, nanos)));
    }

    /** A customer rated an answer: 1 = thumbs up, -1 = thumbs down (the controller has already rejected other values). */
    public void feedback(int rating) {
        ratings(rating > 0 ? "up" : "down").increment();
    }
}
