package com.example.ragchat.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

class BackupHeartbeatTest {

    private final Clock clock = Clock.fixed(Instant.parse("2026-01-02T03:00:00Z"), ZoneOffset.UTC);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);

    private double age(org.mockito.stubbing.Answer<Object> stored) {
        when(jdbc.query(anyString(), ArgumentMatchers.<ResultSetExtractor<Object>>any())).thenAnswer(stored);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new BackupHeartbeat(jdbc, clock).bindTo(registry);
        return registry.get("rag.backup.age.seconds").gauge().value();
    }

    @Test
    void theAgeIsThatOfTheRecordedBackup() {
        assertThat(age(i -> "2026-01-01T02:30:00Z")).isEqualTo(24.5 * 3600);
    }

    @Test
    void whatCannotBeReadIsReportedAsUnknownNotAsFresh() {
        assertThat(age(i -> null)).isNaN();
        assertThat(age(i -> "yesterday")).isNaN();
        assertThat(age(i -> { throw new DataAccessResourceFailureException("down"); })).isNaN();
    }
}
