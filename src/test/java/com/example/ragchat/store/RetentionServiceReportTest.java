package com.example.ragchat.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.config.RetentionProperties;
import org.junit.jupiter.api.Test;

class RetentionServiceReportTest {

    @Test
    void reportsAddUpAndKnowWhenNothingWasDeleted() {
        var a = new RetentionService.Report(1, 2, 3);
        var b = new RetentionService.Report(10, 20, 30);

        assertThat(a.plus(b)).isEqualTo(new RetentionService.Report(11, 22, 33));
        assertThat(new RetentionService.Report(0, 0, 0).isEmpty()).isTrue();
        assertThat(a.isEmpty()).isFalse();
    }

    @Test
    void aRetentionPeriodOfZeroDeletesNothingAndTouchesNoDatabase() {
        // The JdbcTemplate is null: if the service tried to use it, this would throw.
        var service = new RetentionService(null, new RetentionProperties(0, 5000, 60, 5), null);

        assertThat(service.purgeOlderThan(0).isEmpty()).isTrue();
        assertThat(service.purgeOlderThan(-3).isEmpty()).isTrue();
    }
}
