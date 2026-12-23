package com.example.ragchat.observability;

import com.example.ragchat.chat.ChatService;
import com.example.ragchat.ingest.IndexStatus;
import com.example.ragchat.llm.LlmClient;
import com.example.ragchat.llm.ResilientLlmClient;
import com.example.ragchat.ops.ServiceModeSwitch;
import com.example.ragchat.web.ChatAdmission;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

/**
 * Meters that read state other classes already keep: the admission gate (how busy, how much was refused), the Claude circuit
 * breaker, the day's token budget, and the turns that were answered but not stored. They are read when the registry is scraped, so
 * nothing here adds work to a request.
 *
 * <p>The connection pool and the JVM have their own meters from Spring Boot (Hikari, memory, GC, threads); they are not repeated.
 */
@Component
public class ServiceMetrics implements SmartInitializingSingleton {

    private final MeterRegistry registry;
    private final ChatAdmission admission;
    private final ChatService chat;
    private final LlmClient llm;
    private final ServiceModeSwitch serviceMode;

    private final IndexStatus index;

    public ServiceMetrics(
            MeterRegistry registry, ChatAdmission admission, ChatService chat, LlmClient llm, ServiceModeSwitch serviceMode,
            IndexStatus index) {
        this.index = index;
        this.serviceMode = serviceMode;
        this.registry = registry;
        this.admission = admission;
        this.chat = chat;
        this.llm = llm;
    }

    /**
     * Not a {@code MeterBinder}: Spring Boot applies those while it is still creating the registry, and this class needs
     * {@link ChatService}, which needs the registry through {@link ChatMetrics}. Registering once every bean exists avoids
     * that circle.
     */
    @Override
    public void afterSingletonsInstantiated() {
        bindTo(registry);
    }

    void bindTo(MeterRegistry registry) {
        // Gauge.builder(name, Supplier) holds the supplier STRONGLY in Micrometer 1.18 (read from its bytecode; ServiceMetricsTest checks it after
        // garbage collection). Gauge.builder(name, object, function) holds the object only WEAKLY and reads NaN once it is collected, so a gauge
        // here must either use the Supplier form or read a long-lived Spring bean, as the ones below do.
        Gauge.builder("rag.admission.limit", () -> number(admission.snapshot(), "limit"))
                .description("Most chat requests answered at once on this pod (0 = no limit)").register(registry);
        Gauge.builder("rag.admission.in_flight", () -> number(admission.snapshot(), "inFlight"))
                .description("Chat requests being answered right now").register(registry);
        Gauge.builder("rag.admission.waiting", () -> number(admission.snapshot(), "waiting"))
                .description("Chat requests waiting for a free slot").register(registry);
        FunctionCounter.builder("rag.admission.admitted", admission, a -> number(a.snapshot(), "admitted"))
                .description("Chat requests let in").register(registry);
        FunctionCounter.builder("rag.admission.shed", admission, a -> number(a.snapshot(), "shed429"))
                .description("Chat requests refused with 429 because the pod was busy").register(registry);
        FunctionCounter.builder("rag.chat.turns_not_stored", chat, c -> (double) c.turnsNotStored())
                .description("Answers given whose turn could not be saved").register(registry);
        Gauge.builder("rag.index.rejected", index, i -> i.rejection() == null ? 0 : 1)
                .description("1 while the last document update was refused and the previous documents are being served").register(registry);
        Gauge.builder("rag.service.mode", serviceMode, s -> s.current().ordinal())
                .description("The kill switch: 0 normal, 1 search only, 2 hand-off only").register(registry);
        if (llm instanceof ResilientLlmClient resilient) {
            Gauge.builder("rag.llm.breaker.open", resilient, r -> r.breakerOpen() ? 1 : 0)
                    .description("1 while the Claude circuit breaker is open (answers come from search mode)").register(registry);
            Gauge.builder("rag.llm.calls.in_flight", resilient, ResilientLlmClient::callsInFlight)
                    .description("Claude calls in progress on this pod; these no longer hold an admission slot").register(registry);
            Gauge.builder("rag.llm.daily_tokens.used", resilient, ResilientLlmClient::tokensUsedToday)
                    .description("Tokens spent today (UTC) against the daily budget; 0 when there is no budget").register(registry);
            Gauge.builder("rag.llm.daily_tokens.limit", resilient, ResilientLlmClient::tokenBudget)
                    .description("The daily token budget; 0 when there is none").register(registry);
        }
    }

    private static double number(Map<String, Object> snapshot, String key) {
        Object v = snapshot.get(key);
        return v instanceof Number n ? n.doubleValue() : 0;
    }
}
