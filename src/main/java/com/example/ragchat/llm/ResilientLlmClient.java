package com.example.ragchat.llm;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Wraps the real LLM with a circuit breaker and a fallback (design doc, section 6.2).
 *
 * <p>If the primary fails, or the breaker is open, the customer gets the search-mode answer instead of an error.
 * If the primary already streamed part of an answer before failing, we say so rather than silently splicing text.
 */
public class ResilientLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(ResilientLlmClient.class);

    private final LlmClient primary;
    private final LlmClient fallback;
    private final CircuitBreaker breaker;

    public ResilientLlmClient(LlmClient primary, LlmClient fallback, CircuitBreaker breaker) {
        this.primary = primary;
        this.fallback = fallback;
        this.breaker = breaker;
    }

    @Override
    public LlmResult generate(LlmRequest request, Consumer<String> onToken) {
        if (breaker.allowRequest()) {
            AtomicBoolean streamedAnything = new AtomicBoolean(false);
            try {
                LlmResult result = primary.generate(request, tok -> {
                    streamedAnything.set(true);
                    onToken.accept(tok);
                });
                breaker.recordSuccess();
                return result;
            } catch (RuntimeException e) {
                breaker.recordFailure();
                log.warn("Primary LLM failed ({}); falling back to search mode", e.toString());
                if (streamedAnything.get()) {
                    onToken.accept("\n\n(The answer was interrupted. Here are the relevant source passages instead.)\n\n");
                }
            }
        } else {
            log.warn("Circuit breaker open; serving search mode without calling the LLM");
        }
        return fallback.generate(request, onToken).asDegraded();
    }

    @Override
    public String name() {
        return primary.name() + " (with search-mode fallback)";
    }
}
