package com.example.ragchat.store;

import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** The record of operator actions. Rows are added and read; the service has no way to change or delete them. */
@Repository
public class AdminAuditRepository {

    private static final int MAX_CHARS = 500;

    public record Entry(Instant at, String actor, String action, String detail, int status) {}

    private final JdbcTemplate jdbc;

    public AdminAuditRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void record(String actor, String action, String detail, int status) {
        jdbc.update("INSERT INTO admin_audit (actor, action, detail, status) VALUES (?, ?, ?, ?)",
                cut(actor), cut(action), cut(detail), status);
    }

    /** Newest first. */
    public List<Entry> latest(int limit) {
        return jdbc.query("SELECT at, actor, action, detail, status FROM admin_audit ORDER BY id DESC LIMIT ?",
                (rs, n) -> new Entry(rs.getTimestamp(1).toInstant(), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5)),
                limit);
    }

    private static String cut(String value) {
        return value == null || value.length() <= MAX_CHARS ? value : value.substring(0, MAX_CHARS);
    }
}
