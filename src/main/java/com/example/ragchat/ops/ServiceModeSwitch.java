package com.example.ragchat.ops;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The current {@link ServiceMode}, kept in the database so that all instances follow one switch. Each instance re-reads it at
 * most every {@link #REFRESH}, so a change reaches all of them within that time.
 *
 * <p>If it cannot be read the last known mode stays in force: a switched-off service is not switched on again by a database
 * fault.
 */
@Component
public class ServiceModeSwitch {

    static final Duration REFRESH = Duration.ofSeconds(5);

    private static final Logger log = LoggerFactory.getLogger(ServiceModeSwitch.class);

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private volatile ServiceMode mode = ServiceMode.NORMAL;
    private volatile Instant readAgainAt = Instant.MIN;

    @Autowired
    public ServiceModeSwitch(JdbcTemplate jdbc) {
        this(jdbc, Clock.systemUTC());
    }

    ServiceModeSwitch(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public ServiceMode current() {
        Instant now = clock.instant();
        if (!now.isBefore(readAgainAt)) {
            readAgainAt = now.plus(REFRESH);   // set first: one reader at a time is enough, the others use what is known
            try {
                mode = read();
            } catch (RuntimeException e) {
                log.warn("Could not read the service mode; keeping {}: {}", mode, e.toString());
            }
        }
        return mode;
    }

    /** Sets the mode for all instances; this one follows at once. */
    public void set(ServiceMode next) {
        jdbc.update("INSERT INTO service_setting (name, value, updated_at) VALUES ('mode', ?, now()) "
                + "ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, updated_at = now()", next.name());
        ServiceMode previous = mode;
        mode = next;
        readAgainAt = clock.instant().plus(REFRESH);
        log.warn("Service mode changed from {} to {}", previous, next);
    }

    private ServiceMode read() {
        String value = jdbc.query("SELECT value FROM service_setting WHERE name = 'mode'",
                rs -> rs.next() ? rs.getString(1) : null);
        return value == null ? ServiceMode.NORMAL : ServiceMode.parse(value);
    }
}
