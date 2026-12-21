package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.ragchat.chat.CommitGate;
import com.example.ragchat.chat.RequestCancelledException;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The deadline and the save point: a turn that is stored is never answered with a 503, and a 503 never stored a turn. Time
 * bounds are generous on purpose (the author's Docker VM is often saturated).
 */
class RequestDeadlineCommitTest {

    @Test
    void aRequestThatIsAlreadySavingWhenTimeRunsOutIsAllowedToFinishAndTheCallerGetsItsReply() {
        RequestDeadline deadline = new RequestDeadline(200, 10_000);
        AtomicBoolean saved = new AtomicBoolean();

        String reply = deadline.call(() -> {
            CommitGate.beginCommit();
            sleep(700);                  // the save takes longer than the deadline
            saved.set(true);
            return "reply";
        });

        assertThat(reply).isEqualTo("reply");
        assertThat(saved).as("the turn was stored, and the caller was told so").isTrue();
    }

    @Test
    void aRequestThatHasNotStartedSavingWhenTimeRunsOutIsCancelledAndSavesNothing() throws Exception {
        RequestDeadline deadline = new RequestDeadline(200, 10_000);
        AtomicBoolean saved = new AtomicBoolean();
        AtomicBoolean refused = new AtomicBoolean();
        CountDownLatch workerEnded = new CountDownLatch(1);

        assertThatThrownBy(() -> deadline.call(() -> {
            try {
                try {
                    Thread.sleep(1_000);       // still working when the deadline passes; the interrupt ends this sleep
                } catch (InterruptedException ignored) {
                    // carries on to the save, as a worker that was past its last check would
                }
                CommitGate.beginCommit();
                saved.set(true);
            } catch (RequestCancelledException e) {
                refused.set(true);
            } finally {
                workerEnded.countDown();
            }
            return "reply";
        })).isInstanceOf(RequestDeadlineException.class);

        assertThat(workerEnded.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(refused).as("the save was refused").isTrue();
        assertThat(saved).as("nothing was stored for a request answered 503").isFalse();
    }

    @Test
    void aSaveThatIsStuckPastTheGraceIsGivenUpOn() throws Exception {
        RequestDeadline deadline = new RequestDeadline(100, 300);
        CountDownLatch workerInterrupted = new CountDownLatch(1);

        long started = System.nanoTime();
        assertThatThrownBy(() -> deadline.call(() -> {
            CommitGate.beginCommit();
            try {
                Thread.sleep(20_000);
            } catch (InterruptedException e) {
                workerInterrupted.countDown();
            }
            return "never";
        })).isInstanceOf(RequestDeadlineException.class);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(elapsedMs).as("deadline plus grace, not the 20 s the save would take").isBetween(380L, 8_000L);
        assertThat(workerInterrupted.await(5, TimeUnit.SECONDS)).as("the stuck save is told to stop").isTrue();
    }

    @Test
    void streamingWorkThatIsAlreadySavingIsNotReportedAsTimedOut() throws Exception {
        RequestDeadline deadline = new RequestDeadline(150, 10_000);
        AtomicInteger reports = new AtomicInteger();
        CountDownLatch finished = new CountDownLatch(1);

        deadline.runAsync(() -> {
            CommitGate.beginCommit();
            sleep(600);
            finished.countDown();
        }, reports::incrementAndGet);

        assertThat(finished.await(5, TimeUnit.SECONDS)).as("the save finished").isTrue();
        Thread.sleep(300);
        assertThat(reports).as("no error event for a turn that was stored").hasValue(0);
    }

    @Test
    void streamingWorkThatHasNotStartedSavingIsReportedOnceAndSavesNothing() throws Exception {
        RequestDeadline deadline = new RequestDeadline(200, 10_000);
        AtomicInteger reports = new AtomicInteger();
        AtomicBoolean saved = new AtomicBoolean();
        AtomicBoolean refused = new AtomicBoolean();
        CountDownLatch workerEnded = new CountDownLatch(1);
        CountDownLatch reported = new CountDownLatch(1);

        deadline.runAsync(() -> {
            try {
                try {
                    Thread.sleep(1_000);
                } catch (InterruptedException ignored) {
                    // carries on to the save
                }
                CommitGate.beginCommit();
                saved.set(true);
            } catch (RequestCancelledException e) {
                refused.set(true);
            } finally {
                workerEnded.countDown();
            }
        }, () -> {
            reports.incrementAndGet();
            reported.countDown();
        });

        assertThat(reported.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(workerEnded.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(300);
        assertThat(reports).hasValue(1);
        assertThat(refused).isTrue();
        assertThat(saved).isFalse();
    }

    /**
     * The property the gate exists for, under the race itself: a deadline of a few milliseconds against work that takes a
     * few milliseconds, so some calls finish in time, some are cancelled, and some reach their save just as time runs out.
     * Every call must end one of two ways: answered with its turn stored, or refused with nothing stored.
     */
    @Test
    void noTurnIsEverStoredForARequestThatWasAnswered503() {
        RequestDeadline deadline = new RequestDeadline(3, 10_000);
        Random random = new Random(42);
        AtomicInteger stored = new AtomicInteger();
        int answered = 0;
        int refused = 0;
        int rounds = 600;

        for (int i = 0; i < rounds; i++) {
            long before = random.nextInt(5);
            long during = random.nextInt(3);
            try {
                deadline.call(() -> {
                    try {
                        Thread.sleep(before);
                    } catch (InterruptedException e) {
                        throw new RequestCancelledException();
                    }
                    CommitGate.beginCommit();
                    stored.incrementAndGet();
                    sleep(during);          // the save itself
                    return "reply";
                });
                answered++;
            } catch (RequestDeadlineException | RequestCancelledException e) {
                refused++;
            }
        }

        assertThat(answered + refused).isEqualTo(rounds);
        assertThat(stored.get())
                .as("stored turns vs answered requests (answered=" + answered + ", refused=" + refused + ")")
                .isEqualTo(answered);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
