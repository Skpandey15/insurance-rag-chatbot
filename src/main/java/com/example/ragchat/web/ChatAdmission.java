package com.example.ragchat.web;

import com.example.ragchat.config.LimitsProperties;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * How many chat requests this instance answers at the same time, and what happens to the rest.
 *
 * <p>An answer is CPU-bound (embedding, retrieval, cross-encoder). The first valid load test
 * ({@code eval/load-test-2026-12-21/}) showed throughput stops growing at about 4 concurrent answers; past that every extra request
 * only waits. Waiting was not harmless: with 256 callers the requests queued inside the service, held database connections
 * while they waited for a CPU, and 9 % of them failed with "Database unavailable" after their CPU work was already done. This
 * gate moves the waiting to the front door, where it is cheap and bounded:
 * <ul>
 *   <li>up to {@code max-concurrent-chats} requests are being answered at once;
 *   <li>a request over that waits at most {@code chat-queue-wait-millis} for a slot (first come, first served);
 *   <li>if none frees up in time it is refused with HTTP 429 and {@code Retry-After}, before any retrieval or embedding work
 *       is done and before a database connection is taken.
 * </ul>
 *
 * <p>It does not decide who is asking (that is the per-client rate limit) and it knows nothing about paths: see
 * {@link ChatAdmissionInterceptor} for where it is applied. A slot is held by a {@link Permit}; releasing a permit twice frees
 * one slot, not two.
 */
@Component
public class ChatAdmission {

    private static final Logger log = LoggerFactory.getLogger(ChatAdmission.class);

    /** The log line about shed requests is written at most this often (one line, with a count), not once per refusal. */
    static final long REPORT_EVERY_NANOS = TimeUnit.SECONDS.toNanos(10);

    /** One slot. Release it exactly when the request has finished; a second release does nothing. */
    public static final class Permit {
        private final AtomicBoolean released = new AtomicBoolean();
        private final Runnable onRelease;

        private Permit(Runnable onRelease) {
            this.onRelease = onRelease;
        }

        public void release() {
            if (released.compareAndSet(false, true)) {
                onRelease.run();
            }
        }
    }

    private final int limit;
    private final long waitNanos;
    private final int retryAfterSeconds;
    private final Semaphore slots;                     // null = no limit
    private final LongSupplier nanoClock;
    private final Consumer<String> report;
    private final AtomicInteger active = new AtomicInteger();   // permits held now; kept with or without a limit, so the metric is honest either way
    private final LongAdder admitted = new LongAdder();
    private final LongAdder shed = new LongAdder();
    private final LongAdder shedSinceReport = new LongAdder();
    private final AtomicLong lastReport;

    @Autowired
    public ChatAdmission(LimitsProperties limits) {
        this(limits.maxConcurrentChats(), limits.chatQueueWaitMillis(), limits.chatRetryAfterSeconds(), System::nanoTime, log::warn);
    }

    /** For tests: a clock and a place to send the (throttled) report line. */
    ChatAdmission(int limit, long waitMillis, int retryAfterSeconds, LongSupplier nanoClock, Consumer<String> report) {
        this.limit = Math.max(0, limit);
        this.waitNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0, waitMillis));
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);   // Retry-After is whole seconds; 0 would mean "retry at once"
        this.slots = this.limit > 0 ? new Semaphore(this.limit, true) : null;   // fair: first come, first served
        this.nanoClock = nanoClock;
        this.report = report;
        this.lastReport = new AtomicLong(nanoClock.getAsLong() - REPORT_EVERY_NANOS);   // the first refusal is reported at once
    }

    /**
     * Takes a slot, waiting up to the configured time for one to free up.
     *
     * @return the permit to release when the request is finished, or empty when the service is saturated (answer 429)
     */
    public Optional<Permit> tryAdmit() {
        if (slots == null) {
            admitted.increment();
            active.incrementAndGet();
            return Optional.of(new Permit(active::decrementAndGet));
        }
        try {
            if (slots.tryAcquire(waitNanos, TimeUnit.NANOSECONDS)) {
                admitted.increment();
                active.incrementAndGet();
                return Optional.of(new Permit(() -> {
                    active.decrementAndGet();   // before the slot is given back, so this never reads above the limit
                    slots.release();
                }));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();   // shutting down: refuse, and keep the flag for the caller
        }
        recordShed();
        return Optional.empty();
    }

    public int retryAfterSeconds() {
        return retryAfterSeconds;
    }

    public int limit() {
        return limit;
    }

    /** Requests being answered right now (counted even when there is no limit). */
    public int inFlight() {
        return active.get();
    }

    /** Requests refused with 429 since the start. */
    public long shedTotal() {
        return shed.sum();
    }

    /** For the operator's stats endpoint: where the gate stands and how much it has refused. */
    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("limit", limit);
        out.put("waitMillis", TimeUnit.NANOSECONDS.toMillis(waitNanos));
        out.put("inFlight", inFlight());
        out.put("waiting", slots == null ? 0 : slots.getQueueLength());
        out.put("admitted", admitted.sum());
        out.put("shed429", shed.sum());
        return out;
    }

    private void recordShed() {
        shed.increment();
        shedSinceReport.increment();
        long now = nanoClock.getAsLong();
        long last = lastReport.get();
        if (now - last >= REPORT_EVERY_NANOS && lastReport.compareAndSet(last, now)) {
            long since = shedSinceReport.sumThenReset();
            report.accept("Chat is at its limit (" + inFlight() + " of " + limit + " answers in progress): " + since
                    + (since == 1 ? " request was" : " requests were") + " answered 429 since the last report ("
                    + shed.sum() + " since the start). Each waited up to " + TimeUnit.NANOSECONDS.toMillis(waitNanos)
                    + " ms for a slot.");
        }
    }
}
