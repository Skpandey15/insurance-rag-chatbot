package com.example.ragchat.llm;

import static org.assertj.core.api.Assertions.assertThat;

import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.example.ragchat.config.AppProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The real Claude client (SDK and HTTP stack included) against a stand-in for the API that fails the ways a slow or busy
 * service fails. A hand-written stub client cannot show these: the retries and the timeout exceptions come from the SDK.
 */
@Timeout(20)
class ClaudeFailureFallbackTest {

    private interface Reply {
        void send(HttpExchange exchange) throws IOException, InterruptedException;
    }

    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch received = new CountDownLatch(1);
    private final AtomicInteger calls = new AtomicInteger();
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final DailyTokenBudget budget = new DailyTokenBudget(100_000, Clock.systemUTC());
    private HttpServer server;

    @AfterEach
    void stop() {
        release.countDown();
        if (server != null) {
            server.stop(0);
        }
        threads.shutdownNow();
    }

    private ResilientLlmClient clientFor(Reply reply, int timeoutSeconds, CircuitBreaker breaker) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(threads);
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            received.countDown();
            try {
                reply.send(exchange);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        var cfg = new AppProperties.Llm("claude", "claude-opus-5-5", "low", 4096, timeoutSeconds, 3, 30);
        var claude = new ClaudeLlmClient(cfg, AnthropicOkHttpClient.builder()
                .apiKey("test-key")
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort()));
        return new ResilientLlmClient(claude, new ExtractiveLlmClient(), breaker, 0, 0, budget);
    }

    private static CircuitBreaker breaker(int threshold) {
        return new CircuitBreaker(threshold, Duration.ofSeconds(30), Clock.systemUTC());
    }

    private static LlmRequest question() {
        return new LlmRequest("system", List.of(), "question", List.of());
    }

    private Reply neverAnswers() {
        return exchange -> release.await();
    }

    private static Reply status(int code, String retryAfter) {
        return exchange -> {
            if (retryAfter != null) {
                exchange.getResponseHeaders().add("retry-after", retryAfter);
            }
            exchange.sendResponseHeaders(code, -1);
        };
    }

    @Test
    void aHungClaudeFallsBackToSearchModeAndOpensTheBreaker() throws IOException {
        CircuitBreaker breaker = breaker(3);
        ResilientLlmClient client = clientFor(neverAnswers(), 1, breaker);

        for (int i = 0; i < 3; i++) {
            assertThat(client.generate(question(), token -> { }).degraded()).isTrue();
        }

        assertThat(calls).as("one attempt each: retries would outlast the request deadline").hasValue(3);
        assertThat(breaker.allowRequest()).as("three timeouts open the breaker").isFalse();
    }

    @Test
    void aRateLimitWithALongWaitFallsBackAtOnce() throws IOException {
        ResilientLlmClient client = clientFor(status(429, "55"), 30, breaker(3));
        long started = System.nanoTime();

        assertThat(client.generate(question(), token -> { }).degraded()).isTrue();

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
        assertThat(calls).hasValue(1);
    }

    @Test
    void aServerErrorFallsBackWithoutRetrying() throws IOException {
        ResilientLlmClient client = clientFor(status(500, null), 30, breaker(3));

        assertThat(client.generate(question(), token -> { }).degraded()).isTrue();

        assertThat(calls).hasValue(1);
    }

    @Test
    void anAnswerThatStallsHalfWayIsFollowedByThePassages() throws IOException {
        CircuitBreaker breaker = breaker(1);
        ResilientLlmClient client = clientFor(exchange -> {
            exchange.getResponseHeaders().add("content-type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            String events = """
                    event: message_start
                    data: {"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant",\
                    "model":"claude-opus-5-5","content":[],"stop_reason":null,"stop_sequence":null,\
                    "usage":{"input_tokens":1,"output_tokens":1}}}

                    event: content_block_start
                    data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Partial "}}

                    """;
            exchange.getResponseBody().write(events.getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            release.await();
        }, 1, breaker);
        StringBuilder shown = new StringBuilder();

        assertThat(client.generate(question(), shown::append).degraded()).isTrue();

        assertThat(shown.toString()).startsWith("Partial ").contains("The answer was interrupted");
        assertThat(breaker.allowRequest()).isFalse();
        assertThat(budget.used()).as("1 input token, plus the 8 characters streamed at 4 a token").isEqualTo(3);
    }

    @Test
    void ourOwnCancelOfACallInFlightIsStillNotCountedAgainstTheBreaker() throws Exception {
        CircuitBreaker breaker = breaker(1);
        ResilientLlmClient client = clientFor(neverAnswers(), 30, breaker);
        AtomicReference<Object> outcome = new AtomicReference<>();
        // A virtual thread interrupted while it waits for the reply: what RequestDeadline does when time is up.
        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                outcome.set(client.generate(question(), token -> { }));
            } catch (RuntimeException e) {
                outcome.set(e);
            }
        });
        assertThat(received.await(10, TimeUnit.SECONDS)).isTrue();

        worker.interrupt();
        worker.join(Duration.ofSeconds(10));

        assertThat(outcome.get()).as("no search-mode answer for a caller already told to retry").isInstanceOf(RuntimeException.class);
        assertThat(breaker.allowRequest()).isTrue();
    }
}
