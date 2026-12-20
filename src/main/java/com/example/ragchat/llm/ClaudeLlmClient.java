package com.example.ragchat.llm;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.helpers.BetaMessageAccumulator;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaRawMessageStreamEvent;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.example.ragchat.config.AppProperties;
import java.time.Duration;
import java.util.function.Consumer;

/**
 * Answer generation with Claude through the official Anthropic Java SDK, streamed token by token.
 *
 * <p>Choices worth knowing:
 * <ul>
 *   <li><b>Streaming</b> so the first words appear quickly (time-to-first-token is the UX metric).
 *   <li><b>Effort = low</b> by default: thinking is always on for this model, and for a chat answer grounded in
 *       supplied sources a little reasoning is enough. Effort is the main latency/cost lever.
 *   <li><b>Server-side refusal fallback</b> enabled, as recommended for this model family.
 *   <li>Credentials come from the SDK's standard resolution (ANTHROPIC_API_KEY, or a signed-in profile).
 * </ul>
 */
public class ClaudeLlmClient implements LlmClient {

    private final AnthropicClient client;
    private final AppProperties.Llm cfg;

    public ClaudeLlmClient(AppProperties.Llm cfg) {
        this.cfg = cfg;
        this.client = AnthropicOkHttpClient.builder()
                .fromEnv()
                .timeout(Duration.ofSeconds(cfg.timeoutSeconds()))
                .build();
    }

    @Override
    public LlmResult generate(LlmRequest request, Consumer<String> onToken) {
        MessageCreateParams.Builder builder = MessageCreateParams.builder()
                .model(cfg.model())
                .maxTokens((long) cfg.maxTokens())
                .system(request.systemPrompt())
                .outputConfig(BetaOutputConfig.builder()
                        .effort(BetaOutputConfig.Effort.of(cfg.effort()))
                        .build())
                .fallbacksDefault()
                .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01);

        for (Turn turn : request.history()) {
            if ("assistant".equals(turn.role())) {
                builder.addAssistantMessage(turn.content());
            } else {
                builder.addUserMessage(turn.content());
            }
        }
        builder.addUserMessage(request.userMessage());

        BetaMessageAccumulator accumulator = BetaMessageAccumulator.create();
        try (StreamResponse<BetaRawMessageStreamEvent> stream =
                client.beta().messages().createStreaming(builder.build())) {
            stream.stream()
                    .peek(accumulator::accumulate)
                    .flatMap(event -> event.contentBlockDelta().stream())
                    .flatMap(delta -> delta.delta().text().stream())
                    .forEach(text -> onToken.accept(text.text()));
        }

        BetaMessage message = accumulator.message();
        boolean refused = message.stopReason().map(BetaStopReason.REFUSAL::equals).orElse(false);
        String text = message.content().stream()
                .flatMap(block -> block.text().stream())
                .map(t -> t.text())
                .reduce("", String::concat);
        return new LlmResult(
                text,
                cfg.model(),
                message.usage().inputTokens(),
                message.usage().outputTokens(),
                false,
                refused);
    }

    @Override
    public String name() {
        return "claude:" + cfg.model();
    }
}
