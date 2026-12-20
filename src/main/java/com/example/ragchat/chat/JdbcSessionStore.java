package com.example.ragchat.chat;

import com.example.ragchat.config.AppProperties;
import com.example.ragchat.config.LimitsProperties;
import com.example.ragchat.llm.Turn;
import java.sql.Array;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Sessions in Postgres, so any replica can serve any request and a restart or a killed pod does not lose a
 * conversation. Holds REDACTED text only, like the rest of the database.
 *
 * <p>Two requests for the same conversation at the same moment overwrite each other (last write wins). One
 * customer types one message at a time, so that is accepted. Idle sessions expire after the TTL and are deleted
 * at most once a minute per instance.
 */
@Component
@ConditionalOnProperty(name = "app.session-store", havingValue = "postgres")
public class JdbcSessionStore implements SessionStore {

    private static final long PURGE_EVERY_MILLIS = 60_000;

    private final JdbcTemplate jdbc;
    private final int ttlSeconds;
    private final int maxSessions;
    private final int keepTurns;
    private final AtomicLong lastPurge = new AtomicLong(0);

    public JdbcSessionStore(JdbcTemplate jdbc, AppProperties props, LimitsProperties limits) {
        this.jdbc = jdbc;
        this.ttlSeconds = props.chat().sessionTtlMinutes() * 60;
        this.maxSessions = limits.maxSessions();
        this.keepTurns = Math.max(2, props.chat().historyTurns() * 2);
    }

    @Override
    public Session getOrCreate(String conversationId) {
        purgeExpiredSometimes();
        List<Session> found = jdbc.query(
                "SELECT state, product, subject, owner, turn_roles, turn_texts FROM sessions "
                        + "WHERE conv_id = ? AND updated_at > now() - make_interval(secs => ?)",
                (rs, n) -> Session.restore(
                        turns(rs.getArray("turn_roles"), rs.getArray("turn_texts")),
                        rs.getString("state"), rs.getString("product"), rs.getString("subject"), rs.getString("owner")),
                conversationId, ttlSeconds);
        if (!found.isEmpty()) {
            return found.get(0);
        }
        if (maxSessions > 0) {
            Integer live = jdbc.queryForObject("SELECT count(*) FROM sessions", Integer.class);
            if (live != null && live >= maxSessions) {
                throw new SessionLimitException(maxSessions);
            }
        }
        return new Session();
    }

    @Override
    public void save(String conversationId, Session session) {
        List<Turn> turns = session.recentTurns(keepTurns);
        String[] roles = turns.stream().map(Turn::role).toArray(String[]::new);
        String[] texts = turns.stream().map(Turn::content).toArray(String[]::new);
        jdbc.update(con -> {
            var ps = con.prepareStatement(
                    "INSERT INTO sessions (conv_id, state, product, subject, owner, turn_roles, turn_texts, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, now()) "
                            + "ON CONFLICT (conv_id) DO UPDATE SET state = EXCLUDED.state, product = EXCLUDED.product, "
                            + "subject = COALESCE(EXCLUDED.subject, sessions.subject), "
                            + "owner = COALESCE(sessions.owner, EXCLUDED.owner), "
                            + "turn_roles = EXCLUDED.turn_roles, turn_texts = EXCLUDED.turn_texts, updated_at = now()");
            ps.setString(1, conversationId);
            ps.setString(2, session.state());
            ps.setString(3, session.product());
            ps.setString(4, session.subject());
            ps.setString(5, session.owner());
            ps.setArray(6, con.createArrayOf("text", roles));
            ps.setArray(7, con.createArrayOf("text", texts));
            return ps;
        });
    }

    @Override
    public void remove(String conversationId) {
        jdbc.update("DELETE FROM sessions WHERE conv_id = ?", conversationId);
    }

    @Override
    public int removeByOwner(String owner) {
        return jdbc.update("DELETE FROM sessions WHERE owner = ?", owner);
    }

    private static List<Turn> turns(Array roles, Array texts) throws SQLException {
        String[] r = (String[]) roles.getArray();
        String[] t = (String[]) texts.getArray();
        List<Turn> out = new ArrayList<>();
        for (int i = 0; i < Math.min(r.length, t.length); i++) {
            out.add(new Turn(r[i], t[i]));
        }
        return out;
    }

    private void purgeExpiredSometimes() {
        long now = System.currentTimeMillis();
        long last = lastPurge.get();
        if (now - last >= PURGE_EVERY_MILLIS && lastPurge.compareAndSet(last, now)) {
            jdbc.update("DELETE FROM sessions WHERE updated_at < now() - make_interval(secs => ?)", ttlSeconds);
        }
    }
}
