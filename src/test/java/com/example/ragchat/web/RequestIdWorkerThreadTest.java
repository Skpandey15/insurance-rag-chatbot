package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

/** The work of a chat request runs on another thread than the request; its log lines must still carry the request's id. */
class RequestIdWorkerThreadTest {

    @BeforeEach
    void onARequestThread() {
        MDC.put("requestId", "abc123def456");
    }

    @AfterEach
    void done() {
        MDC.clear();
    }

    @Test
    void theSynchronousWorkerSeesTheId() {
        RequestDeadline deadline = new RequestDeadline(5_000);
        assertThat(deadline.call(() -> Thread.currentThread().getName() + " " + MDC.get("requestId")))
                .startsWith("chat-").endsWith(" abc123def456");
        assertThat(MDC.get("requestId")).isEqualTo("abc123def456");   // the caller's own is untouched
    }

    @Test
    void withNoDeadlineTheWorkStaysOnTheCallerAndSoDoesTheId() {
        assertThat(new RequestDeadline(0).call(() -> MDC.get("requestId"))).isEqualTo("abc123def456");
        assertThat(MDC.get("requestId")).isEqualTo("abc123def456");
    }

    @Test
    void theStreamingWorkerSeesTheId() throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        CountDownLatch ran = new CountDownLatch(1);
        new RequestDeadline(5_000).runAsync(() -> {
            seen.set(MDC.get("requestId"));
            ran.countDown();
        }, () -> {});
        assertThat(ran.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(seen.get()).isEqualTo("abc123def456");
    }

    @Test
    void theLineAboutAMissedDeadlineCarriesTheId() throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        CountDownLatch timedOut = new CountDownLatch(1);
        new RequestDeadline(50).runAsync(() -> {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, () -> {
            seen.set(MDC.get("requestId"));
            timedOut.countDown();
        });
        assertThat(timedOut.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(seen.get()).isEqualTo("abc123def456");
    }
}
