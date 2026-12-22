package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.ragchat.chat.ChatMetrics;
import com.example.ragchat.chat.ChatRequest;
import com.example.ragchat.chat.ChatResult;
import com.example.ragchat.chat.ChatService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** What the chat controller records: the first token only when the stream accepted it, and requests stopped at their deadline. */
class ChatControllerMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ChatService chat = mock(ChatService.class);
    private final RequestDeadline deadline = new RequestDeadline(30_000);
    private final ChatController controller = new ChatController(chat, deadline, new ChatMetrics(registry));

    private long firstTokens() {
        var timer = registry.find("rag.chat.first_token").timer();
        return timer == null ? 0 : timer.count();
    }

    /** Runs one streamed chat in which the service offers the given tokens, after {@code beforeTokens} has run on the returned emitter. */
    private void stream(List<String> tokens, Consumer<SseEmitter> beforeTokens) throws InterruptedException {
        CountDownLatch emitterReady = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        SseEmitter[] holder = new SseEmitter[1];
        when(chat.chat(any(ChatRequest.class), any(), any(), any())).thenAnswer(inv -> {
            try {
                assertThat(emitterReady.await(10, TimeUnit.SECONDS)).isTrue();
                beforeTokens.accept(holder[0]);
                Consumer<String> onToken = inv.getArgument(2);
                for (String t : tokens) {
                    onToken.accept(t);
                }
                return new ChatResult("c", "m", "a", List.of(), false, false, true, 0.7, "ANSWERED", "extractive", 5, 0, 0, true);
            } finally {
                finished.countDown();
            }
        });
        holder[0] = controller.chat(new ChatRequest(null, "How do I file a claim?", null), null, null);
        emitterReady.countDown();
        assertThat(finished.await(10, TimeUnit.SECONDS)).as("the request ran to its end").isTrue();
        Thread.sleep(50);   // the controller's own bookkeeping after the service returns
    }

    @Test
    void aTokenTheStreamAcceptedIsCountedOnceNoMatterHowManyFollow() throws Exception {
        stream(List.of("a", "b", "c"), emitter -> {});
        assertThat(firstTokens()).isEqualTo(1);
    }

    @Test
    void aTokenTheStreamRefusedBecauseItWasAlreadyClosedIsNotCounted() throws Exception {
        stream(List.of("a"), SseEmitter::complete);   // the deadline or the client timeout ended the stream first
        assertThat(firstTokens()).as("nothing was delivered, so there is no first token").isZero();
    }

    @Test
    void noTokensMeansNoFirstTokenSample() throws Exception {
        stream(List.of(), emitter -> {});
        assertThat(firstTokens()).isZero();
    }

    private double deadlines(String endpoint) {
        var counter = registry.find("rag.chat.deadline_exceeded").tag("endpoint", endpoint).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void aSyncRequestStoppedAtItsDeadlineIsCountedAndStillAnswered503ByTheHandler() {
        var slow = new ChatController(chat, new RequestDeadline(100), new ChatMetrics(registry));
        when(chat.chat(any(ChatRequest.class), any(), any(), any())).thenAnswer(inv -> {
            Thread.sleep(5_000);
            return null;
        });

        org.junit.jupiter.api.Assertions.assertThrows(RequestDeadlineException.class,
                () -> slow.chatSync(new ChatRequest(null, "How do I file a claim?", null), null, null));

        assertThat(deadlines("sync")).isEqualTo(1);
        assertThat(deadlines("stream")).isZero();
    }

    @Test
    void aStreamedRequestStoppedAtItsDeadlineIsCountedEvenThoughItsStatusIs200() throws Exception {
        var slow = new ChatController(chat, new RequestDeadline(100), new ChatMetrics(registry));
        when(chat.chat(any(ChatRequest.class), any(), any(), any())).thenAnswer(inv -> {
            Thread.sleep(5_000);
            return null;
        });

        slow.chat(new ChatRequest(null, "How do I file a claim?", null), null, null);
        long until = System.nanoTime() + 10_000_000_000L;
        while (deadlines("stream") == 0 && System.nanoTime() < until) {
            Thread.sleep(10);
        }

        assertThat(deadlines("stream")).isEqualTo(1);
        assertThat(deadlines("sync")).isZero();
    }

    @Test
    void aRequestThatFinishesInTimeCountsNoDeadline() {
        when(chat.chat(any(ChatRequest.class), any(), any(), any())).thenReturn(
                new ChatResult("c", "m", "a", List.of(), false, false, true, 0.7, "ANSWER", "extractive", 5, 0, 0, true));

        controller.chatSync(new ChatRequest(null, "How do I file a claim?", null), null, null);

        assertThat(deadlines("sync")).isZero();
        assertThat(registry.find("rag.chat.deadline_exceeded").counter()).isNull();
    }
}
