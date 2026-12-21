package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.chat.RequestCancelledException;
import com.example.ragchat.chat.SessionLimitException;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

class ApiExceptionHandlerTest {

    private final ApiExceptionHandler handler = new ApiExceptionHandler();

    @Test
    void aDatabaseOutageIsA503WithRetryAfterNotA500() {
        var r1 = handler.databaseUnavailable(new CannotGetJdbcConnectionException("no connection", new SQLException("down")));
        var r2 = handler.databaseUnavailable(new DataAccessResourceFailureException("down"));
        var r3 = handler.databaseUnavailable(new QueryTimeoutException("slow"));
        for (var r : java.util.List.of(r1, r2, r3)) {
            assertThat(r.getStatusCode().value()).isEqualTo(503);
            assertThat(r.getHeaders().getFirst("Retry-After")).isEqualTo("5");
            assertThat(r.getBody().get("error")).contains("temporarily unavailable");
        }
    }

    @Test
    void aLockWaitThatTimedOutIsA503TooNotA500() {
        var r = handler.databaseUnavailable(new CannotAcquireLockException("canceling statement due to lock timeout"));
        assertThat(r.getStatusCode().value()).isEqualTo(503);
        assertThat(r.getHeaders().getFirst("Retry-After")).isEqualTo("5");
    }

    @Test
    void aRequestPastItsDeadlineIsA503WithRetryAfterAndNoInternals() {
        for (RuntimeException e : java.util.List.of(new RequestDeadlineException(45_000), new RequestCancelledException())) {
            var r = handler.tooSlow(e);
            assertThat(r.getStatusCode().value()).isEqualTo(503);
            assertThat(r.getHeaders().getFirst("Retry-After")).isEqualTo("5");
            assertThat(r.getBody().get("error")).contains("taking too long").doesNotContain("45000").doesNotContain("deadline");
        }
    }

    @Test
    void aFullServiceIsA503AndDoesNotLeakInternals() {
        var r = handler.tooManySessions(new SessionLimitException(10000));
        assertThat(r.getStatusCode().value()).isEqualTo(503);
        assertThat(r.getHeaders().getFirst("Retry-After")).isEqualTo("30");
        assertThat(r.getBody().get("error")).doesNotContain("10000");
    }

    @Test
    void badInputIsStillA400() {
        var r = handler.badRequest(new IllegalArgumentException("message is required"));
        assertThat(r.getStatusCode().value()).isEqualTo(400);
    }
}
