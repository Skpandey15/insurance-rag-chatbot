package com.example.ragchat.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The one-shot switch between a request's deadline and its save point. */
class CommitGateTest {

    @Test
    void withoutADeadlineThereIsNoGateAndCommittingIsAlwaysAllowed() {
        assertThatCode(CommitGate::beginCommit).doesNotThrowAnyException();
    }

    @Test
    void ifTheDeadlineWinsTheRequestIsRefusedTheSave() {
        CommitGate gate = new CommitGate();
        assertThat(gate.tryCancel()).isTrue();
        gate.bindAround(() -> {
            assertThatThrownBy(CommitGate::beginCommit).isInstanceOf(RequestCancelledException.class);
            return null;
        });
    }

    @Test
    void ifTheRequestIsAlreadySavingTheDeadlineCannotCancelIt() {
        CommitGate gate = new CommitGate();
        gate.bindAround(() -> {
            CommitGate.beginCommit();
            return null;
        });
        assertThat(gate.tryCancel()).isFalse();
    }

    @Test
    void askingToCommitTwiceIsFine() {
        CommitGate gate = new CommitGate();
        gate.bindAround(() -> {
            CommitGate.beginCommit();
            assertThatCode(CommitGate::beginCommit).doesNotThrowAnyException();
            return null;
        });
    }

    @Test
    void theGateIsNotLeftOnTheThreadAfterTheWork() {
        new CommitGate().bindAround(() -> null);
        assertThatCode(CommitGate::beginCommit).as("no gate any more, so nothing to refuse").doesNotThrowAnyException();
    }

    /** Both sides at the same instant, many times: always exactly one winner, never both and never neither. */
    @Test
    void exactlyOneSideWinsEveryTimeEvenWhenTheyArriveTogether() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            int both = 0;
            int neither = 0;
            for (int i = 0; i < 5_000; i++) {
                CommitGate gate = new CommitGate();
                CyclicBarrier start = new CyclicBarrier(2);
                Future<Boolean> deadline = pool.submit(() -> {
                    start.await();
                    return gate.tryCancel();
                });
                Future<Boolean> worker = pool.submit(() -> {
                    start.await();
                    return gate.bindAround(() -> {
                        try {
                            CommitGate.beginCommit();
                            return true;
                        } catch (RequestCancelledException e) {
                            return false;
                        }
                    });
                });
                boolean cancelled = deadline.get(10, TimeUnit.SECONDS);
                boolean committed = worker.get(10, TimeUnit.SECONDS);
                if (cancelled && committed) {
                    both++;
                } else if (!cancelled && !committed) {
                    neither++;
                }
            }
            assertThat(both).as("deadline cancelled AND request saved").isZero();
            assertThat(neither).as("deadline refused AND request refused").isZero();
        } finally {
            pool.shutdownNow();
        }
    }
}
