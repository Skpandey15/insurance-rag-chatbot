package com.example.ragchat.observability;

import com.example.ragchat.store.ReviewRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

/**
 * How much is waiting in the review queue. Read from the database at most twice a minute, whatever the scrape rate, and kept
 * at the last value while the database cannot be reached (other alerts cover that).
 */
@Component
public class ReviewMetrics implements SmartInitializingSingleton {

    private static final Duration REFRESH = Duration.ofSeconds(30);
    private static final Logger log = LoggerFactory.getLogger(ReviewMetrics.class);

    private final MeterRegistry registry;
    private final ReviewRepository reviews;
    private final Clock clock = Clock.systemUTC();
    private volatile ReviewRepository.Waiting waiting = new ReviewRepository.Waiting(0, 0);
    private volatile Instant readAgainAt = Instant.MIN;

    public ReviewMetrics(MeterRegistry registry, ReviewRepository reviews) {
        this.registry = registry;
        this.reviews = reviews;
    }

    @Override
    public void afterSingletonsInstantiated() {
        Gauge.builder("rag.reviews.open", this, m -> m.waiting().answers())
                .description("Thumbs-down answers nobody has reviewed yet").register(registry);
        Gauge.builder("rag.reviews.oldest_age_seconds", this, m -> m.waiting().oldestSeconds())
                .description("How long the oldest unreviewed thumbs-down has waited; 0 when none does").register(registry);
    }

    private ReviewRepository.Waiting waiting() {
        Instant now = clock.instant();
        if (!now.isBefore(readAgainAt)) {
            readAgainAt = now.plus(REFRESH);
            try {
                waiting = reviews.waiting();
            } catch (RuntimeException e) {
                log.warn("Could not read the review queue: {}", e.toString());
            }
        }
        return waiting;
    }
}
