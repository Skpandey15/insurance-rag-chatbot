package com.example.ragchat.store;

import com.example.ragchat.llm.TokenLedger;
import java.sql.Date;
import java.time.LocalDate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** The day's token total in Postgres, one row a day. */
@Repository
public class JdbcTokenLedger implements TokenLedger {

    private final JdbcTemplate jdbc;

    public JdbcTokenLedger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public long add(LocalDate day, long tokens) {
        // One statement, so two instances adding at once cannot lose each other's tokens.
        Long total = jdbc.queryForObject(
                "INSERT INTO token_usage (day, tokens) VALUES (?, ?) "
                        + "ON CONFLICT (day) DO UPDATE SET tokens = token_usage.tokens + EXCLUDED.tokens RETURNING tokens",
                Long.class, Date.valueOf(day), tokens);
        return total == null ? 0 : total;
    }

    @Override
    public long total(LocalDate day) {
        return jdbc.query("SELECT tokens FROM token_usage WHERE day = ?",
                rs -> rs.next() ? rs.getLong(1) : 0L, Date.valueOf(day));
    }
}
