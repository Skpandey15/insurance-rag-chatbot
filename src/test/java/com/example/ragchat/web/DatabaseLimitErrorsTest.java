package com.example.ragchat.web;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * What a customer sees when Postgres enforces one of its limits. The failure goes through a real {@link JdbcTemplate} (so
 * Spring's own default exception translation applies, the same as in the application) and then through the real
 * {@link ApiExceptionHandler}.
 *
 * <p>This replaces an earlier test that fed the states to the Postgres error-code translator: that is not the translator
 * Spring 7 uses by default, and it said lock timeouts were mapped when the live run showed they became a 500.
 */
class DatabaseLimitErrorsTest {

    /** Runs "a statement" that fails with the given SQLSTATE, the way the driver reports a server-side limit. */
    @RestController
    static class Probe {
        private final JdbcTemplate jdbc;

        Probe(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @GetMapping("/probe/{sqlState}")
        String probe(@PathVariable String sqlState) {
            return jdbc.execute((ConnectionCallback<String>) con -> {
                throw new SQLException("simulated server error", sqlState);
            });
        }
    }

    private static MockMvc mvc() throws Exception {
        DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(mock(Connection.class));
        return MockMvcBuilders.standaloneSetup(new Probe(new JdbcTemplate(ds)))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @ParameterizedTest(name = "SQLSTATE {0} is a 503 with Retry-After")
    @ValueSource(strings = {
            "57014",   // statement_timeout: canceling statement due to statement timeout
            "55P03",   // lock_timeout: canceling statement due to lock timeout (found uncategorised by the live run)
            "08006",   // connection failure (the driver's own socketTimeout ends this way)
            "08003",   // connection does not exist / closed (a worker interrupted by the deadline)
            "53300"    // too many connections
    })
    void everyLimitPostgresReportsIsATryAgainNotAnError(String sqlState) throws Exception {
        mvc().perform(get("/probe/" + sqlState))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "5"));
    }

    @Test
    void aDatabaseErrorThatIsNotALimitIsStillA500SoRealBugsAreNotHiddenAsTryAgain() throws Exception {
        mvc().perform(get("/probe/XX000")).andExpect(status().isInternalServerError());   // internal_error: not a limit
    }
}
