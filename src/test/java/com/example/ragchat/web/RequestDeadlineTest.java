package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * The request deadline. The upper time bounds are generous on purpose: the Docker VM on the author's machine is often
 * saturated, and a test that fails only because the machine is slow proves nothing.
 */
class RequestDeadlineTest {

    @Test
    void workThatFinishesInTimeReturnsItsResult() {
        assertThat(new RequestDeadline(5_000).call(() -> "answer")).isEqualTo("answer");
    }

    @Test
    void workThatRunsPastTheDeadlineIsStoppedAndTheCallerGetsAnAnswerAtOnce() throws Exception {
        RequestDeadline deadline = new RequestDeadline(300);
        CountDownLatch workerWasInterrupted = new CountDownLatch(1);

        long started = System.nanoTime();
        assertThatThrownBy(() -> deadline.call(() -> {
            try {
                Thread.sleep(20_000);
            } catch (InterruptedException e) {
                workerWasInterrupted.countDown();
            }
            return "too late";
        })).isInstanceOf(RequestDeadlineException.class);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(elapsedMs).as("the caller must not wait for the slow work").isBetween(250L, 5_000L);
        assertThat(workerWasInterrupted.await(5, TimeUnit.SECONDS)).as("the worker is told to stop").isTrue();
    }

    @Test
    void theWorksOwnExceptionIsRethrownAsItIsSoTheNormalErrorHandlingStillApplies() {
        RequestDeadline deadline = new RequestDeadline(5_000);
        assertThatThrownBy(() -> deadline.call(() -> {
            throw new IllegalArgumentException("message is required");
        })).isInstanceOf(IllegalArgumentException.class).hasMessage("message is required");
    }

    @Test
    void aDeadlineOfZeroMeansNoDeadlineAndTheWorkRunsOnTheCallersThread() {
        Thread caller = Thread.currentThread();
        AtomicReference<Thread> ranOn = new AtomicReference<>();
        new RequestDeadline(0).call(() -> {
            ranOn.set(Thread.currentThread());
            return null;
        });
        assertThat(ranOn.get()).isSameAs(caller);
    }

    /**
     * The case the deadline exists for: a call that is blocked reading from a server that never answers (a database or HTTP
     * server that went silent). Interrupting the virtual thread must abort the read, or the thread and its connection stay
     * stuck for ever. A local server that accepts and then says nothing stands in for the database.
     */
    @Test
    void aReadBlockedOnASilentServerIsAbortedWhenTheDeadlinePasses() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            AtomicReference<Throwable> readEndedWith = new AtomicReference<>();
            CountDownLatch readEnded = new CountDownLatch(1);
            RequestDeadline deadline = new RequestDeadline(500);

            long started = System.nanoTime();
            assertThatThrownBy(() -> deadline.call(() -> {
                try (Socket s = new Socket(InetAddress.getLoopbackAddress(), silent.getLocalPort())) {
                    return s.getInputStream().read();   // blocks: the server never writes
                } catch (Exception e) {
                    readEndedWith.set(e);
                    return -1;
                } finally {
                    readEnded.countDown();
                }
            })).isInstanceOf(RequestDeadlineException.class);

            assertThat((System.nanoTime() - started) / 1_000_000).isBetween(450L, 5_000L);
            assertThat(readEnded.await(5, TimeUnit.SECONDS)).as("the blocked read is released").isTrue();
            assertThat(readEndedWith.get()).as("by an exception, not by data").isInstanceOf(java.io.IOException.class);
        }
    }

    @Test
    void streamingWorkThatRunsPastTheDeadlineIsInterruptedAndTheTimeoutIsReportedOnce() throws Exception {
        RequestDeadline deadline = new RequestDeadline(300);
        CountDownLatch interrupted = new CountDownLatch(1);
        AtomicInteger reports = new AtomicInteger();
        CountDownLatch reported = new CountDownLatch(1);

        deadline.runAsync(() -> {
            try {
                Thread.sleep(20_000);
            } catch (InterruptedException e) {
                interrupted.countDown();
            }
        }, () -> {
            reports.incrementAndGet();
            reported.countDown();
        });

        assertThat(reported.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(300);
        assertThat(reports).as("reported exactly once").hasValue(1);
    }

    @Test
    void streamingWorkThatFinishesInTimeIsNeverReportedAsTimedOut() throws Exception {
        RequestDeadline deadline = new RequestDeadline(400);
        AtomicInteger reports = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(1);

        deadline.runAsync(done::countDown, reports::incrementAndGet);

        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(900);   // well past the deadline
        assertThat(reports).hasValue(0);
    }
}
