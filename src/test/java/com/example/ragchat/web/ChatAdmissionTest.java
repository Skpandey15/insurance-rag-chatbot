package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * The admission gate on its own, with real threads. Every test here fails when the behaviour it names is broken on purpose
 * (the mutations tried are listed in eval/load-test-2026-12-22/NOTES.md).
 */
class ChatAdmissionTest {

    private static ChatAdmission gate(int limit, long waitMillis) {
        return new ChatAdmission(limit, waitMillis, 1, System::nanoTime, line -> {});
    }

    private static void waitUntilQueued(ChatAdmission gate, int waiters) throws InterruptedException {
        long until = System.nanoTime() + 5_000_000_000L;
        while ((int) gate.snapshot().get("waiting") < waiters) {
            assertThat(System.nanoTime()).as("the waiter reached the queue").isLessThan(until);
            Thread.sleep(2);
        }
    }

    @Test
    void admitsUpToTheLimitAndRefusesTheNextOneWhenThereIsNoWait() {
        ChatAdmission g = gate(2, 0);
        Optional<ChatAdmission.Permit> a = g.tryAdmit();
        Optional<ChatAdmission.Permit> b = g.tryAdmit();
        assertThat(a).isPresent();
        assertThat(b).isPresent();
        assertThat(g.inFlight()).isEqualTo(2);

        assertThat(g.tryAdmit()).as("a third request while two are being answered").isEmpty();
        assertThat(g.shedTotal()).isEqualTo(1);
        assertThat(g.inFlight()).as("a refused request holds nothing").isEqualTo(2);
    }

    @Test
    void aReleasedSlotCanBeTakenAgain() {
        ChatAdmission g = gate(1, 0);
        ChatAdmission.Permit first = g.tryAdmit().orElseThrow();
        assertThat(g.tryAdmit()).isEmpty();
        first.release();
        assertThat(g.inFlight()).isZero();
        assertThat(g.tryAdmit()).as("the slot is free again").isPresent();
    }

    @Test
    void releasingAPermitTwiceFreesOneSlotNotTwo() {
        ChatAdmission g = gate(1, 0);
        ChatAdmission.Permit p = g.tryAdmit().orElseThrow();
        p.release();
        p.release();   // e.g. the stream ended and the container also reports completion
        ChatAdmission.Permit taken = g.tryAdmit().orElseThrow();
        assertThat(g.tryAdmit()).as("a double release must not let a second request in beside the first").isEmpty();
        taken.release();
    }

    @Test
    void aRequestWaitsForASlotThatFreesUpWithinTheConfiguredTime() throws Exception {
        ChatAdmission g = gate(1, 5_000);
        ChatAdmission.Permit held = g.tryAdmit().orElseThrow();
        List<Optional<ChatAdmission.Permit>> got = new ArrayList<>();
        Thread waiter = new Thread(() -> got.add(g.tryAdmit()));
        waiter.setDaemon(true);
        waiter.start();
        waitUntilQueued(g, 1);
        assertThat(got).as("still waiting").isEmpty();

        held.release();
        waiter.join(5_000);

        assertThat(got).hasSize(1);
        assertThat(got.get(0)).as("it got the slot that freed up, no 429").isPresent();
        assertThat(g.shedTotal()).isZero();
    }

    @Test
    void aRequestThatWaitsTheConfiguredTimeWithoutGettingASlotIsRefused() {
        ChatAdmission g = gate(1, 150);
        g.tryAdmit().orElseThrow();   // never released
        long t0 = System.nanoTime();
        Optional<ChatAdmission.Permit> second = g.tryAdmit();
        long waitedMs = (System.nanoTime() - t0) / 1_000_000;

        assertThat(second).isEmpty();
        assertThat(waitedMs).as("it did wait for the configured time before giving up").isGreaterThanOrEqualTo(140);
        assertThat(waitedMs).as("and not much longer").isLessThan(3_000);
        assertThat(g.shedTotal()).isEqualTo(1);
    }

    @Test
    void neverMoreThanTheLimitAreInsideAtOnceUnderHeavyContention() throws Exception {
        final int limit = 4;
        final int threads = 64;
        final int perThread = 25;
        ChatAdmission g = gate(limit, 3);   // shorter than the "work", so a full house really does refuse
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger maxInside = new AtomicInteger();
        AtomicInteger admitted = new AtomicInteger();
        AtomicInteger refused = new AtomicInteger();
        CyclicBarrier start = new CyclicBarrier(threads);
        List<Thread> all = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            Thread th = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        Optional<ChatAdmission.Permit> p = g.tryAdmit();
                        if (p.isEmpty()) {
                            refused.incrementAndGet();
                            continue;
                        }
                        admitted.incrementAndGet();
                        maxInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
                        Thread.sleep(4);   // the "work"
                        inside.decrementAndGet();
                        p.get().release();
                    }
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            all.add(th);
            th.setDaemon(true);
            th.start();
        }
        for (Thread th : all) {
            th.join(60_000);
        }

        assertThat(maxInside.get()).as("the limit holds however many threads push").isLessThanOrEqualTo(limit);
        assertThat(maxInside.get()).as("and the test really did contend for the slots").isEqualTo(limit);
        assertThat(admitted.get() + refused.get()).as("every request was either admitted or refused").isEqualTo(threads * perThread);
        assertThat(refused.get()).as("64 threads against 4 slots, 4 ms of work and 3 ms of waiting: some must be refused").isGreaterThan(0);
        assertThat(admitted.get()).isGreaterThan(0);
        assertThat(g.inFlight()).as("every slot came back").isZero();
        assertThat(g.snapshot().get("admitted")).isEqualTo((long) admitted.get());
        assertThat(g.shedTotal()).isEqualTo(refused.get());
    }

    @Test
    void aLimitOfZeroSwitchesTheGateOff() {
        ChatAdmission g = gate(0, 0);
        java.util.List<ChatAdmission.Permit> held = new java.util.ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            held.add(g.tryAdmit().orElseThrow());
        }
        assertThat(g.shedTotal()).as("a limit of 0 never refuses").isZero();
        assertThat(g.inFlight()).as("the requests are still counted, so the metric is honest").isEqualTo(1000);
        held.forEach(ChatAdmission.Permit::release);
        assertThat(g.inFlight()).isZero();
    }

    @Test
    void refusalsAreReportedOncePerWindowWithACountNotOnceEach() {
        AtomicLong clock = new AtomicLong(1_000_000_000_000L);
        List<String> lines = new ArrayList<>();
        ChatAdmission g = new ChatAdmission(1, 0, 1, clock::get, lines::add);
        g.tryAdmit().orElseThrow();

        for (int i = 0; i < 1000; i++) {
            assertThat(g.tryAdmit()).isEmpty();
        }
        assertThat(lines).as("the first refusal is reported at once, the other 999 are counted, not reported").hasSize(1);

        clock.addAndGet(ChatAdmission.REPORT_EVERY_NANOS);
        assertThat(g.tryAdmit()).isEmpty();
        assertThat(lines).hasSize(2);
        assertThat(lines.get(1)).contains("1000 requests were answered 429").contains("1001 since the start");
    }

    @Test
    void retryAfterIsAtLeastOneSecond() {
        assertThat(new ChatAdmission(8, 0, 0, System::nanoTime, l -> {}).retryAfterSeconds()).isEqualTo(1);
        assertThat(new ChatAdmission(8, 0, -5, System::nanoTime, l -> {}).retryAfterSeconds()).isEqualTo(1);
        assertThat(new ChatAdmission(8, 0, 7, System::nanoTime, l -> {}).retryAfterSeconds()).isEqualTo(7);
    }

    @Test
    void withNoLimitTheRequestsBeingAnsweredAreStillCounted() {
        // A pod with max-concurrent-chats = 0 lets everything in, and its in-flight gauge used to read 0 however busy it was.
        ChatAdmission g = gate(0, 0);
        var a = g.tryAdmit().orElseThrow();
        var b = g.tryAdmit().orElseThrow();
        var c = g.tryAdmit().orElseThrow();
        assertThat(g.inFlight()).isEqualTo(3);
        assertThat(g.snapshot().get("inFlight")).isEqualTo(3);
        b.release();
        b.release();   // a second release frees nothing more
        assertThat(g.inFlight()).isEqualTo(2);
        a.release();
        c.release();
        assertThat(g.inFlight()).isZero();
        assertThat(g.snapshot().get("admitted")).isEqualTo(3L);
    }

    @Test
    void inFlightNeverReadsAboveTheLimitWhileSlotsAreTakenAndGivenBackConcurrently() throws Exception {
        ChatAdmission g = gate(3, 50);
        java.util.concurrent.atomic.AtomicInteger highest = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        Thread watcher = new Thread(() -> {
            while (!stop.get()) {
                highest.accumulateAndGet(g.inFlight(), Math::max);
            }
        });
        watcher.start();
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 400; i++) {
                pool.submit(() -> g.tryAdmit().ifPresent(p -> {
                    Thread.onSpinWait();
                    p.release();
                }));
            }
        }
        stop.set(true);
        watcher.join();
        assertThat(highest.get()).isLessThanOrEqualTo(3);
        assertThat(g.inFlight()).isZero();
    }
}
