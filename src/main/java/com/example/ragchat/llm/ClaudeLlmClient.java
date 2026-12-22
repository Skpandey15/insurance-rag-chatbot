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
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Answer generation with Claude through the official Anthropic Java SDK, streamed token by token.
 *
 * <p>Choices worth knowing:
 * <ul>
 *   <li><b>Streaming</b> so the first words appear quickly (time-to-first-token is the UX metric).
 *   <li><b>Effort = low</b> by default: thinking is always on for this model, and for a chat answer grounded in
 *       supplied sources a little reasoning is enough. Effort is the main latency/cost lever.
 *   <li><b>One attempt, no retries</b>: there is a search-mode answer to fall back to, and a waiting customer.
 *   <li><b>Server-side refusal fallback</b> enabled, as recommended for this model family.
 *   <li>Credentials come from the SDK's standard resolution (ANTHROPIC_API_KEY, or a signed-in profile).
 * </ul>
 */
public class ClaudeLlmClient implements LlmClient {

    private final AnthropicClient client;
    private final AppProperties.Llm cfg;

    public ClaudeLlmClient(AppProperties.Llm cfg) {
        this(cfg, AnthropicOkHttpClient.builder().fromEnv());
    }

    /** For tests: the same client against a stand-in, with an explicit key and address. */
    ClaudeLlmClient(AppProperties.Llm cfg, AnthropicOkHttpClient.Builder sdk) {
        this.cfg = cfg;
        // No SDK retries. Its default of 2 waits out a timeout (or a rate limit's retry-after) again and again, past the
        // request deadline, so the caller got an error instead of the search-mode answer. One attempt, then fall back.
        this.client = sdk
                .maxRetries(0)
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
        AtomicLong inputTokens = new AtomicLong(-1);   // -1 until Claude says it has started
        AtomicLong streamedChars = new AtomicLong();
        try (StreamResponse<BetaRawMessageStreamEvent> stream =
                client.beta().messages().createStreaming(builder.build())) {
            stream.stream()
                    .peek(accumulator::accumulate)
                    .peek(event -> event.messageStart()
                            .ifPresent(start -> inputTokens.set(start.message().usage().inputTokens())))
                    .flatMap(event -> event.contentBlockDelta().stream())
                    .flatMap(delta -> delta.delta().text().stream())
                    .forEach(text -> {
                        streamedChars.addAndGet(text.text().length());
                        onToken.accept(text.text());
                    });
        } catch (RuntimeException e) {
            if (inputTokens.get() < 0) {
                throw e;   // nothing was started, so nothing was spent
            }
            throw new InterruptedStreamException(e, inputTokens.get(), streamedChars.get() / 4);   // about 4 characters a token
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
