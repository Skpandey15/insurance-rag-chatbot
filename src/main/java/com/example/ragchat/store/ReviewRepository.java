package com.example.ragchat.store;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The thumbs-down answers a person still has to look at: one entry per rated answer, however often it was rated. It reads the
 * conversation log, so an entry disappears with that log ({@code app.retention.message-days}), reviewed or not.
 */
@Repository
public class ReviewRepository {

    /** {@code sources} is what the answer was built from; it is empty once those passages have been indexed again. */
    public record Item(
            String messageId, Instant answeredAt, int ratings, String comments, String state, String product, String question,
            String answer, String decision, List<String> sources) {}

    public record Waiting(int answers, double oldestSeconds) {}

    private static final String OPEN = "f.rating = -1 AND f.reviewed_at IS NULL";

    private static final String ITEMS = """
            SELECT f.msg_id, a.created_at AS answered_at, count(*) AS ratings,
                   string_agg(f.comment, ' | ' ORDER BY f.id) AS comments, c.state, c.product,
                   q.content_redacted AS question, a.content_redacted AS answer, a.decision,
                   ARRAY(SELECT ch.doc_id || ' > ' || ch.section_path FROM chunks ch
                         WHERE ch.chunk_id = ANY (a.retrieved_chunk_ids) ORDER BY ch.doc_id, ch.ordinal) AS sources
            FROM feedback f
            JOIN messages a ON a.msg_id = f.msg_id
            JOIN conversations c ON c.conv_id = a.conv_id
            LEFT JOIN messages q ON q.msg_id = a.msg_id || '-q'
            WHERE %s
            GROUP BY f.msg_id, a.msg_id, c.conv_id, q.msg_id
            ORDER BY min(f.created_at), f.msg_id
            LIMIT ?
            """;

    private final JdbcTemplate jdbc;

    public ReviewRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Oldest first: that is the one deleted soonest. */
    public List<Item> open(int limit) {
        return jdbc.query(ITEMS.formatted(OPEN), (rs, n) -> item(rs), limit);
    }

    public Optional<Item> findOpen(String messageId) {
        return jdbc.query(ITEMS.formatted(OPEN + " AND f.msg_id = ?"), (rs, n) -> item(rs), messageId, 1).stream().findFirst();
    }

    /** Closes every open rating of this answer; 0 if there was none (already reviewed, or gone). */
    public int close(String messageId, String outcome, String note, String reviewer) {
        return jdbc.update("UPDATE feedback f SET reviewed_at = now(), reviewed_by = ?, outcome = ?, review_note = ? WHERE "
                + OPEN + " AND f.msg_id = ?", reviewer, outcome, note, messageId);
    }

    public Waiting waiting() {
        return jdbc.queryForObject("SELECT count(DISTINCT f.msg_id), COALESCE(EXTRACT(EPOCH FROM now() - min(f.created_at)), 0) "
                + "FROM feedback f WHERE " + OPEN, (rs, n) -> new Waiting(rs.getInt(1), rs.getDouble(2)));
    }

    /** How the answers still in the log were judged. */
    public Map<String, Integer> outcomes() {
        Map<String, Integer> out = new LinkedHashMap<>();
        jdbc.query("SELECT outcome, count(DISTINCT msg_id) FROM feedback WHERE reviewed_at IS NOT NULL GROUP BY outcome ORDER BY outcome",
                rs -> {
                    out.put(rs.getString(1), rs.getInt(2));
                });
        return out;
    }

    private static Item item(ResultSet rs) throws SQLException {
        Array sources = rs.getArray("sources");
        return new Item(rs.getString("msg_id"), rs.getTimestamp("answered_at").toInstant(), rs.getInt("ratings"),
                rs.getString("comments"), rs.getString("state"), rs.getString("product"), rs.getString("question"),
                rs.getString("answer"), rs.getString("decision"), List.of((String[]) sources.getArray()));
    }
}
