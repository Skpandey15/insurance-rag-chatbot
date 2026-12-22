package com.example.ragchat.config;

import com.example.ragchat.llm.CircuitBreaker;
import com.example.ragchat.llm.ClaudeLlmClient;
import com.example.ragchat.llm.DailyTokenBudget;
import com.example.ragchat.llm.ExtractiveLlmClient;
import com.example.ragchat.llm.LlmClient;
import com.example.ragchat.llm.ResilientLlmClient;
import com.example.ragchat.llm.TokenLedger;
import com.example.ragchat.ops.ServiceMode;
import com.example.ragchat.ops.ServiceModeSwitch;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class LlmConfig {

    private static final Logger log = LoggerFactory.getLogger(LlmConfig.class);

    /**
     * provider=auto      -> Claude when ANTHROPIC_API_KEY / ANTHROPIC_AUTH_TOKEN is set, otherwise search mode
     * provider=claude    -> always Claude (use this with a signed-in `ant auth login` profile)
     * provider=extractive-> always search mode
     */
    @Bean
    public LlmClient llmClient(AppProperties props, LimitsProperties limits, TokenLedger ledger, ServiceModeSwitch mode) {
        AppProperties.Llm cfg = props.llm();
        LlmClient searchMode = new ExtractiveLlmClient();

        boolean haveCredentials = isSet("ANTHROPIC_API_KEY") || isSet("ANTHROPIC_AUTH_TOKEN");
        boolean useClaude = "claude".equalsIgnoreCase(cfg.provider())
                || ("auto".equalsIgnoreCase(cfg.provider()) && haveCredentials);

        if (!useClaude) {
            log.warn("LLM: SEARCH MODE only (no Anthropic credentials found, or provider=extractive). "
                    + "Set ANTHROPIC_API_KEY (or APP_LLM_PROVIDER=claude with a signed-in profile) for generated answers.");
            return searchMode;
        }
        log.info("LLM: Claude model={} effort={} (with circuit breaker + search-mode fallback)", cfg.model(), cfg.effort());
        CircuitBreaker breaker = new CircuitBreaker(
                cfg.breakerFailureThreshold(), Duration.ofSeconds(cfg.breakerOpenSeconds()), Clock.systemUTC());
        DailyTokenBudget budget = new DailyTokenBudget(limits.dailyTokenBudget(), Clock.systemUTC(), ledger);
        log.info("LLM limits: {} concurrent calls (wait {} ms), {} tokens per UTC day (0 = unlimited)",
                limits.maxConcurrentLlmCalls(), limits.llmQueueWaitMillis(), limits.dailyTokenBudget());
        return new ResilientLlmClient(
                new ClaudeLlmClient(cfg), searchMode, breaker,
                limits.maxConcurrentLlmCalls(), limits.llmQueueWaitMillis(), budget,
                () -> mode.current() == ServiceMode.NORMAL);
    }

    private static boolean isSet(String env) {
        String v = System.getenv(env);
        return v != null && !v.isBlank();
    }
}
