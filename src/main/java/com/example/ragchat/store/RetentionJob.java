package com.example.ragchat.store;

import com.example.ragchat.config.RetentionProperties;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs the purge on a schedule. Every instance tries; the Postgres lock lets one run at a time. Switched off with
 * {@code app.retention.message-days: 0}.
 */
@Component
public class RetentionJob {

    private static final Logger log = LoggerFactory.getLogger(RetentionJob.class);
    private static final long LOCK_KEY = 7_301_003L;

    private final RetentionService retention;
    private final RetentionProperties props;
    private final DataSource dataSource;

    public RetentionJob(RetentionService retention, RetentionProperties props, DataSource dataSource) {
        this.retention = retention;
        this.props = props;
        this.dataSource = dataSource;
    }

    // The first run waits a few minutes so it never competes with startup and indexing.
    @Scheduled(
            initialDelayString = "${app.retention.initial-delay-minutes:5}",
            fixedDelayString = "${app.retention.every-minutes:60}",
            timeUnit = TimeUnit.MINUTES)
    public void run() {
        if (props.messageDays() <= 0) {
            return;
        }
        try {
            runNow();
        } catch (RuntimeException e) {
            log.warn("Retention purge failed (it will try again at the next run): {}", e.getMessage());
        }
    }

    /** One purge, if no other instance is purging. Empty when another instance holds the lock. */
    public java.util.Optional<RetentionService.Report> runNow() {
        return AdvisoryLock.runExclusively(dataSource, LOCK_KEY, "purging old conversations", () -> {
            RetentionService.Report report = retention.purgeOlderThan(props.messageDays());
            if (report.isEmpty()) {
                log.debug("Retention purge: nothing older than {} days", props.messageDays());
            } else {
                log.info("Retention purge (older than {} days): {} messages, {} feedback, {} conversations deleted",
                        props.messageDays(), report.messages(), report.feedback(), report.conversations());
            }
            return report;
        });
    }
}
