package com.example.ragchat.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

class ServiceModeSwitchTest {

    private Instant now = Instant.parse("2026-01-01T00:00:00Z");
    private final Clock clock = new Clock() {
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    };
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ServiceModeSwitch mode = new ServiceModeSwitch(jdbc, clock);

    private org.mockito.stubbing.OngoingStubbing<Object> stored() {
        return when(jdbc.query(anyString(), ArgumentMatchers.<ResultSetExtractor<Object>>any()));
    }

    @Test
    void itIsNormalUntilSomethingElseIsStored() {
        stored().thenReturn(null);

        assertThat(mode.current()).isEqualTo(ServiceMode.NORMAL);
    }

    @Test
    void theStoredModeIsReadAtMostOnceEveryFiveSeconds() {
        stored().thenReturn("SEARCH_ONLY", "HANDOFF_ONLY");

        assertThat(mode.current()).isEqualTo(ServiceMode.SEARCH_ONLY);
        now = now.plusSeconds(4);
        assertThat(mode.current()).isEqualTo(ServiceMode.SEARCH_ONLY);
        now = now.plusSeconds(1);
        assertThat(mode.current()).as("another instance changed it").isEqualTo(ServiceMode.HANDOFF_ONLY);
    }

    @Test
    void aDatabaseFaultDoesNotSwitchAnythingBackOn() {
        stored().thenReturn("HANDOFF_ONLY").thenThrow(new DataAccessResourceFailureException("down"));
        assertThat(mode.current()).isEqualTo(ServiceMode.HANDOFF_ONLY);
        now = now.plusSeconds(60);

        assertThat(mode.current()).isEqualTo(ServiceMode.HANDOFF_ONLY);
    }

    @Test
    void settingItTakesEffectHereAtOnce() {
        stored().thenReturn(null);
        mode.current();

        mode.set(ServiceMode.SEARCH_ONLY);

        assertThat(mode.current()).isEqualTo(ServiceMode.SEARCH_ONLY);
        verify(jdbc, times(1)).update(anyString(), eq("SEARCH_ONLY"));
    }

    @Test
    void onlyTheThreeNamesAreAccepted() {
        assertThat(ServiceMode.parse(" handoff_only ")).isEqualTo(ServiceMode.HANDOFF_ONLY);
        for (String bad : new String[] {null, "", "off", "HANDOFF"}) {
            assertThatThrownBy(() -> ServiceMode.parse(bad)).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
