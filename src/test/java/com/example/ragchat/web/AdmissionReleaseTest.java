package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.example.ragchat.chat.ChatMetrics;
import com.example.ragchat.chat.ChatRequest;
import com.example.ragchat.chat.ChatResult;
import com.example.ragchat.chat.ChatService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/**
 * The admission slot limits CPU work. A request that is only waiting for the model must not keep it, or a slow model makes
 * the service answer 429 while it is idle, and the search-mode fallback behind the model's own limit is never reached.
 * The real controller and the real interceptor, with a stand-in for the answering itself.
 */
@Timeout(20)
class AdmissionReleaseTest {

    @Configuration
    @EnableWebMvc
    static class MvcOn {}

    private final CountDownLatch model = new CountDownLatch(1);   // "the model answers" when this opens
    private final AtomicInteger started = new AtomicInteger();
    private final ChatAdmission admission = new ChatAdmission(1, 50, 2, System::nanoTime, l -> {});

    @AfterEach
    void open() {
        model.countDown();
    }

    private MockMvc app(boolean givesTheSlotBack) {
        ChatService chat = mock(ChatService.class);
        when(chat.chat(any(ChatRequest.class), any(), any(), any())).thenAnswer(inv -> {
            if (givesTheSlotBack) {
                inv.<Runnable>getArgument(3).run();   // what the client does just before it waits for the model
            }
            started.incrementAndGet();
            model.await(15, TimeUnit.SECONDS);
            return new ChatResult("c", "m", "ok", List.of(), false, false, true, 1.0, "ANSWER", "fake", 1, 0, 0);
        });
        GenericWebApplicationContext ctx = new GenericWebApplicationContext(new MockServletContext());
        new AnnotatedBeanDefinitionReader(ctx).register(MvcOn.class);
        ctx.registerBean(ChatAdmissionConfig.class, () -> new ChatAdmissionConfig(admission));
        ctx.registerBean(ChatController.class, () -> new ChatController(
                chat, new RequestDeadline(0), new ChatMetrics(new SimpleMeterRegistry())));
        ctx.refresh();
        return MockMvcBuilders.webAppContextSetup(ctx).build();
    }

    private static CompletableFuture<Integer> ask(MockMvc mvc, String path) {
        CompletableFuture<Integer> status = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                status.complete(mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"q\"}")).andReturn().getResponse().getStatus());
            } catch (Exception e) {
                status.completeExceptionally(e);
            }
        });
        return status;
    }

    private void awaitStarted(int n) throws InterruptedException {
        long until = System.nanoTime() + 10_000_000_000L;
        while (started.get() < n) {
            assertThat(System.nanoTime()).as(n + " requests are waiting for the model").isLessThan(until);
            Thread.sleep(2);
        }
    }

    @Test
    void aRequestWaitingForTheModelDoesNotHoldTheOnlySlot() throws Exception {
        MockMvc mvc = app(true);
        var first = ask(mvc, "/v1/chat/sync");
        awaitStarted(1);
        var second = ask(mvc, "/v1/chat/sync");
        awaitStarted(2);   // both are waiting for the model at once, with a limit of one

        model.countDown();

        assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(200);
        assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(200);
        assertThat(admission.inFlight()).as("released once, not twice").isZero();
        assertThat(admission.shedTotal()).isZero();
    }

    @Test
    void theStreamingEndpointGivesItsSlotBackToo() throws Exception {
        MockMvc mvc = app(true);
        ask(mvc, "/v1/chat");
        awaitStarted(1);
        ask(mvc, "/v1/chat");
        awaitStarted(2);

        assertThat(admission.shedTotal()).isZero();
    }

    @Test
    void controlWithoutTheReleaseTheSecondCallerIsRefused() throws Exception {
        MockMvc mvc = app(false);
        var first = ask(mvc, "/v1/chat/sync");
        awaitStarted(1);

        assertThat(ask(mvc, "/v1/chat/sync").get(10, TimeUnit.SECONDS)).isEqualTo(429);

        model.countDown();
        assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(200);
    }
}
