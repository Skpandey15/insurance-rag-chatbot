package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.ragchat.config.LimitsProperties;
import com.zaxxer.hikari.HikariDataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;

/**
 * The shipped settings, read from application.yml the way the application reads them. The pool size and the admission limit
 * depend on each other (eval/load-test-2026-12-22/NOTES.md): the pool until 2026-12-22 was the unset default of 10 and the
 * first load test showed requests queueing for it. A number that is not written down cannot be checked, and a limit raised
 * without the pool is the same defect again.
 */
class AdmissionConfigTest {

    /** Held for a long time by background work: indexing and the retention purge each keep a lock connection and a transaction one. */
    private static final int BACKGROUND_CONNECTIONS = 4;
    /** /readyz, feedback, the admin endpoints and a request that is a little slow to give its connection back. */
    private static final int OTHER_CONNECTIONS = 4;

    private static Properties yml() {
        YamlPropertiesFactoryBean f = new YamlPropertiesFactoryBean();
        f.setResources(new ClassPathResource("application.yml"));
        return f.getObject();
    }

    private static LimitsProperties limits(Properties p) {
        return new Binder(new MapConfigurationPropertySource(p)).bind("app.limits", LimitsProperties.class).get();
    }

    @Test
    void theSettingsAreWrittenInTheFileNotLeftToTheDefaults() {
        Properties p = yml();
        for (String key : new String[] {"app.limits.max-concurrent-chats", "app.limits.chat-queue-wait-millis",
                "app.limits.chat-retry-after-seconds", "spring.datasource.hikari.maximum-pool-size"}) {
            assertThat(p.getProperty(key)).as(key + " is set in application.yml (a misspelt key would silently use the default)").isNotNull();
        }
    }

    @Test
    void theAdmissionLimitIsOnAndTheWaitIsShortAndRetryAfterIsAtLeastASecond() {
        Properties p = yml();
        LimitsProperties l = limits(p);

        assertThat(l.maxConcurrentChats()).as("0 would switch the protection off").isGreaterThan(0);
        assertThat(l.chatQueueWaitMillis()).as("a short wait: the caller is waiting").isBetween(0, 1_000);
        assertThat(l.chatRetryAfterSeconds()).as("Retry-After is whole seconds; 0 means retry now").isGreaterThanOrEqualTo(1);
        long connectionTimeoutMs = Long.parseLong(p.getProperty("spring.datasource.hikari.connection-timeout"));
        assertThat((long) l.chatQueueWaitMillis()).as("refuse well before a pool wait would have timed out").isLessThan(connectionTimeoutMs);
        long deadlineMs = Long.parseLong(p.getProperty("app.timeouts.request-deadline-seconds")) * 1000;
        assertThat((long) l.chatQueueWaitMillis()).as("the wait must not eat the request deadline").isLessThan(deadlineMs);
    }

    @Test
    void theWaitTheOwnerChoseIsTheWaitThatShips() {
        // 2026-12-22: chosen after the measured 250 ms / 1000 ms comparison (eval/load-test-2026-12-22/NOTES.md). Changing it is a
        // policy decision about how many callers see a 429 against how long an answered one may wait: change this line on purpose.
        assertThat(limits(yml()).chatQueueWaitMillis()).isEqualTo(1_000);
    }

    @Test
    void thePoolIsLargerThanTheAdmissionLimitPlusTheBackgroundJobsSoAdmittedWorkNeverWaitsForAConnection() {
        Properties p = yml();
        int pool = Integer.parseInt(p.getProperty("spring.datasource.hikari.maximum-pool-size"));
        int admitted = limits(p).maxConcurrentChats();

        assertThat(pool)
                .as("pool of %d for %d admitted chats + %d background + %d other", pool, admitted, BACKGROUND_CONNECTIONS, OTHER_CONNECTIONS)
                .isGreaterThanOrEqualTo(admitted + BACKGROUND_CONNECTIONS + OTHER_CONNECTIONS);
    }

    @Test
    void theDefaultsUsedWhenNothingIsConfiguredAreTheSameSafeValues() {
        LimitsProperties defaults = new Binder(new MapConfigurationPropertySource(new Properties()))
                .bindOrCreate("app.limits", LimitsProperties.class);
        LimitsProperties shipped = limits(yml());

        assertThat(defaults.maxConcurrentChats()).isEqualTo(shipped.maxConcurrentChats());
        assertThat(defaults.chatQueueWaitMillis()).isEqualTo(shipped.chatQueueWaitMillis());
        assertThat(defaults.chatRetryAfterSeconds()).isEqualTo(shipped.chatRetryAfterSeconds());
    }

    @Test
    void theStatsEndpointCanReadThePoolWithoutAStartedPoolAndOnAnyOtherDataSource() {
        Map<String, Object> unstarted = AdminController.poolSnapshot(new HikariDataSource());   // no pool yet: only the configured size
        assertThat(unstarted).containsKey("maximumPoolSize").doesNotContainKey("active");

        assertThat(AdminController.poolSnapshot(Mockito.mock(DataSource.class))).isEmpty();
    }

    // ---- a negative limit must not silently switch the protection off -------------------------------------------------------

    @Configuration
    @EnableConfigurationProperties(LimitsProperties.class)
    static class LimitsOnly {}

    @Test
    void aNegativeAdmissionLimitStopsTheApplicationFromStartingAndNamesTheSetting() {
        new ApplicationContextRunner().withUserConfiguration(LimitsOnly.class)
                .withPropertyValues("app.limits.max-concurrent-chats=-1")
                .run(context -> {
                    assertThat(context).as("the context must fail to start, not start with the gate off").hasFailed();
                    Throwable root = context.getStartupFailure();
                    while (root.getCause() != null) {
                        root = root.getCause();
                    }
                    assertThat(root).isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("app.limits.max-concurrent-chats")
                            .hasMessageContaining("-1")
                            .hasMessageContaining("0 to switch");
                });
    }

    @Test
    void anyNegativeValueIsRefusedWhereverTheRecordIsBuiltNotOnlyWhenBoundFromAFile() {
        for (int bad : new int[] {-1, -8, Integer.MIN_VALUE}) {
            assertThatThrownBy(() -> new LimitsProperties(30, 10, false, true, 100, 8, 1500, 0, bad, 1000, 1, 65536))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("app.limits.max-concurrent-chats");
        }
    }

    @Test
    void zeroKeepsItsDocumentedMeaningNoLimitAndStartsNormally() {
        Properties p = new Properties();
        p.setProperty("app.limits.max-concurrent-chats", "0");
        LimitsProperties zero = limits(p);
        assertThat(zero.maxConcurrentChats()).isZero();

        ChatAdmission off = new ChatAdmission(zero);
        List<ChatAdmission.Permit> held = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            Optional<ChatAdmission.Permit> permit = off.tryAdmit();
            assertThat(permit).as("with 0 = no limit, request %d is admitted although 199 others are still held", i).isPresent();
            held.add(permit.get());
        }
        assertThat(off.shedTotal()).isZero();
        held.forEach(ChatAdmission.Permit::release);
    }

    @Test
    void aPositiveLimitIsStillAccepted() {
        Properties p = new Properties();
        p.setProperty("app.limits.max-concurrent-chats", "3");
        assertThat(limits(p).maxConcurrentChats()).isEqualTo(3);
    }
}
