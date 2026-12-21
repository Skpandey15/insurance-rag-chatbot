package com.example.ragchat.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.ragchat.chat.RequestCancelledException;
import com.example.ragchat.chat.SessionLimitException;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

/**
 * Guards the timeout settings that only a live database exercises: that they are present and that they are ordered so the
 * short one fires first. What the application then does with Postgres's error is in DatabaseLimitErrorsTest; the live check
 * against Postgres is in eval/db-timeouts-2026-12-21/.
 */
class TimeoutConfigTest {

    private static Properties yml() {
        YamlPropertiesFactoryBean f = new YamlPropertiesFactoryBean();
        f.setResources(new ClassPathResource("application.yml"));
        return f.getObject();
    }

    private static long option(String options, String name) {
        Matcher m = Pattern.compile("-c " + name + "=(\\d+)").matcher(options);
        assertThat(m.find()).as(name + " is set in the connection options").isTrue();
        return Long.parseLong(m.group(1));
    }

    @Test
    void everyPooledConnectionStartsWithADatabaseSideLimit() {
        String options = yml().getProperty("spring.datasource.hikari.data-source-properties.options");
        assertThat(options).isNotBlank();
        assertThat(option(options, "statement_timeout")).as("a stalled query must end").isBetween(1_000L, 30_000L);
        assertThat(option(options, "lock_timeout")).as("a wait for someone else's lock must end").isBetween(500L, 30_000L);
    }

    @Test
    void theLimitsAreOrderedSoTheShortestFiresFirst() {
        Properties p = yml();
        long statementMs = option(p.getProperty("spring.datasource.hikari.data-source-properties.options"), "statement_timeout");
        long lockMs = option(p.getProperty("spring.datasource.hikari.data-source-properties.options"), "lock_timeout");
        int socketSeconds = Integer.parseInt(p.getProperty("spring.datasource.hikari.data-source-properties.socketTimeout"));
        int llmSeconds = Integer.parseInt(p.getProperty("app.llm.timeout-seconds"));
        int deadlineSeconds = Integer.parseInt(p.getProperty("app.timeouts.request-deadline-seconds"));

        assertThat(lockMs).as("lock wait must end strictly before the statement limit").isLessThan(statementMs);
        assertThat(socketSeconds * 1000L).as("the driver must not cut off batch work that Postgres still allows (found by review)")
                .isGreaterThan(MaintenanceTimeouts.STATEMENT_MILLIS);
        assertThat(socketSeconds * 1000L).as("the driver backstop must not decide a normal case").isGreaterThan(statementMs);
        assertThat(deadlineSeconds).as("or every slow Claude answer is cut off").isGreaterThan(llmSeconds);
    }

    @Test
    void schemaSqlRaisesItsOwnLimitsAndGivesTheConnectionBackWithThePoolsLimits() throws Exception {
        String sql = new String(new ClassPathResource("schema.sql").getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int set = sql.indexOf("SET statement_timeout");
        int lock = sql.indexOf("SELECT pg_advisory_lock(7301002)");
        int unlock = sql.indexOf("SELECT pg_advisory_unlock(7301002)");
        int reset = sql.indexOf("RESET statement_timeout");
        int resetLock = sql.indexOf("RESET lock_timeout");

        assertThat(set).as("raised before it waits on the advisory lock").isPositive().isLessThan(lock);
        assertThat(sql).contains("SET lock_timeout");
        assertThat(reset).as("reset after the last statement, or the long limit leaks into the pool").isGreaterThan(unlock);
        assertThat(resetLock).isGreaterThan(unlock);
    }

    @Test
    void batchWorkThatForgetsToBeInATransactionFailsLoudlyInsteadOfSilentlyKeepingTheShortLimit() {
        assertThatThrownBy(() -> MaintenanceTimeouts.relax(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("transaction");
    }

    @Test
    void theServiceExceptionsStillExist() {
        // compile-time reference so a rename of these types is noticed here as well as in ApiExceptionHandler
        assertThat(new RequestCancelledException()).isInstanceOf(RuntimeException.class);
        assertThat(new SessionLimitException(1)).isInstanceOf(RuntimeException.class);
    }
}
