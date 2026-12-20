package com.example.ragchat.web;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * A token bucket per client key. A client may send {@code burst} requests at once; after that, one request per
 * {@code 60 / perMinute} seconds. State is in this process, so with N replicas the real limit is up to N times
 * higher: a gateway limit is still needed in front of a scaled-out service.
 */
public class RateLimiter {

    static final int MAX_KEYS = 50_000;
    private static final long IDLE_NANOS = 10L * 60 * 1_000_000_000L;
    private static final String OVERFLOW_KEY = "(overflow)";

    private static final class Bucket {
        double tokens;
        long lastNanos;

        Bucket(double tokens, long lastNanos) {
            this.tokens = tokens;
            this.lastNanos = lastNanos;
        }
    }

    private final int perMinute;
    private final int burst;
    private final LongSupplier nanoClock;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    public RateLimiter(int perMinute, int burst, LongSupplier nanoClock) {
        this.perMinute = perMinute;
        this.burst = Math.max(1, burst);
        this.nanoClock = nanoClock;
    }

    /** @return 0 when the request may go ahead, otherwise how many seconds the client should wait. */
    public long tryAcquire(String key) {
        if (perMinute <= 0) {
            return 0;
        }
        long now = nanoClock.getAsLong();
        String k = key;
        if (!buckets.containsKey(k) && buckets.size() >= MAX_KEYS) {
            prune(now);
            if (buckets.size() >= MAX_KEYS) {
                k = OVERFLOW_KEY; // memory stays bounded: new clients share one bucket while the table is full
            }
        }
        Bucket b = buckets.computeIfAbsent(k, x -> new Bucket(burst, now));
        double perSecond = perMinute / 60.0;
        synchronized (b) {
            double refill = Math.max(0, now - b.lastNanos) / 1e9 * perSecond;
            b.tokens = Math.min(burst, b.tokens + refill);
            b.lastNanos = now;
            if (b.tokens >= 1) {
                b.tokens -= 1;
                return 0;
            }
            return Math.max(1, (long) Math.ceil((1 - b.tokens) / perSecond));
        }
    }

    int trackedClients() {
        return buckets.size();
    }

    private void prune(long now) {
        buckets.entrySet().removeIf(e -> now - e.getValue().lastNanos > IDLE_NANOS);
    }
}
