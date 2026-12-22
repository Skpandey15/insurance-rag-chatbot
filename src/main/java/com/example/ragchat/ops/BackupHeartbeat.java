package com.example.ragchat.ops;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * How long ago the database was last backed up, as the metric {@code rag.backup.age.seconds}. The backup job (k8s/backup.yaml)
 * records the time only after it has restored the backup into a throwaway database, so the age is that of the newest backup
 * known to work. A new database starts the clock when it is created.
 */
@Component
public class BackupHeartbeat implements MeterBinder {

    private static final Duration REFRESH = Duration.ofSeconds(60);

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private volatile Instant lastBackup;
    private volatile Instant readAgainAt = Instant.MIN;

    @Autowired
    public BackupHeartbeat(JdbcTemplate jdbc) {
        this(jdbc, Clock.systemUTC());
    }

    BackupHeartbeat(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("rag.backup.age.seconds", this, BackupHeartbeat::ageSeconds)
                .description("Seconds since the last database backup that was restored successfully").register(registry);
    }

    /** NaN when it cannot be told: the database cannot be read, or nothing sensible is stored. */
    double ageSeconds() {
        Instant now = clock.instant();
        if (!now.isBefore(readAgainAt)) {
            readAgainAt = now.plus(REFRESH);
            try {
                String value = jdbc.query("SELECT value FROM service_setting WHERE name = 'last_backup'",
                        rs -> rs.next() ? rs.getString(1) : null);
                lastBackup = value == null ? null : Instant.parse(value);
            } catch (RuntimeException e) {
                lastBackup = null;   // other alerts cover a database that cannot be read
            }
        }
        Instant known = lastBackup;
        return known == null ? Double.NaN : Duration.between(known, now).toSeconds();
    }
}
