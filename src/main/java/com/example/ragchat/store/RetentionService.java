package com.example.ragchat.store;

import com.example.ragchat.config.RetentionProperties;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes stored conversation data: old data on a schedule ({@link #purgeOlderThan}) and everything about one
 * conversation on request ({@link #eraseConversation}). Each statement removes feedback, then messages, in one step, so
 * a half-deleted message can never be left behind.
 */
@Service
public class RetentionService {

    /** At most this many batches per run, so one run cannot go on for ever; the next run continues. */
    private static final int MAX_BATCHES_PER_RUN = 200;

    public record Report(int feedback, int messages, int conversations) {
        public Report plus(Report o) {
            return new Report(feedback + o.feedback, messages + o.messages, conversations + o.conversations);
        }

        public boolean isEmpty() {
            return feedback == 0 && messages == 0 && conversations == 0;
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final int batchSize;

    public RetentionService(JdbcTemplate jdbc, RetentionProperties props, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.tx = transactions == null ? null : new TransactionTemplate(transactions);   // null only in unit tests that never reach the database
        this.batchSize = Math.max(1, props.batchSize());
    }

    /**
     * Runs {@code work} in one transaction with a longer statement timeout. The purge and the erase requests are batch work,
     * not customer requests: the few-second limit that protects the chat path would cut them off on a busy database. As a
     * side effect the two statements of an erase now commit together.
     */
    private <T> T relaxed(Supplier<T> work) {
        return tx.execute(status -> {
            MaintenanceTimeouts.relax(jdbc);
            return work.get();
        });
    }

    /**
     * Deletes messages (with their feedback) older than {@code days}, then conversations that are old and have no
     * messages left. Age is measured by the database clock, so replicas with different clocks agree.
     *
     * <p>A conversation that is old but still has recent messages is kept. A conversation id used again in the few
     * milliseconds between "no messages left" and the delete would fail to save that one message; the id is a server
     * issued UUID and a session lasts 30 minutes, so this needs a conversation silent for the whole retention period.
     */
    public Report purgeOlderThan(int days) {
        if (days <= 0) {
            return new Report(0, 0, 0);
        }
        Report total = new Report(0, 0, 0);
        for (int i = 0; i < MAX_BATCHES_PER_RUN; i++) {
            Report batch = relaxed(() -> deleteOldMessages(days));
            total = total.plus(batch);
            if (batch.messages() < batchSize) {
                break;
            }
        }
        for (int i = 0; i < MAX_BATCHES_PER_RUN; i++) {
            int gone = relaxed(() -> deleteOldEmptyConversations(days));
            total = total.plus(new Report(0, 0, gone));
            if (gone < batchSize) {
                break;
            }
        }
        return total;
    }

    /** Removes the oldest {@code batchSize} expired messages and their feedback in one statement. */
    private Report deleteOldMessages(int days) {
        Map<String, Object> row = jdbc.queryForMap(
                """
                WITH old AS (
                    SELECT msg_id FROM messages
                    WHERE created_at < now() - make_interval(days => ?)
                    ORDER BY created_at
                    LIMIT ?),
                fb AS (DELETE FROM feedback WHERE msg_id IN (SELECT msg_id FROM old) RETURNING 1),
                msg AS (DELETE FROM messages WHERE msg_id IN (SELECT msg_id FROM old) RETURNING 1)
                SELECT (SELECT count(*) FROM fb) AS feedback, (SELECT count(*) FROM msg) AS messages
                """,
                days, batchSize);
        return new Report(((Number) row.get("feedback")).intValue(), ((Number) row.get("messages")).intValue(), 0);
    }

    private int deleteOldEmptyConversations(int days) {
        return jdbc.update(
                """
                DELETE FROM conversations
                WHERE conv_id IN (
                    SELECT c.conv_id FROM conversations c
                    WHERE c.created_at < now() - make_interval(days => ?)
                      AND NOT EXISTS (SELECT 1 FROM messages m WHERE m.conv_id = c.conv_id)
                    LIMIT ?)
                """,
                days, batchSize);
    }

    /**
     * Erases everything stored about one conversation (a customer's deletion request): feedback, messages and the
     * conversation record. The caller removes any live session separately.
     */
    /**
     * Erases everything stored about one signed-in caller: every conversation they own, its messages and feedback. The
     * live sessions are the session store's job ({@code SessionStore#removeByOwner}). Conversations opened while
     * authentication was off have no owner and are not found by this.
     */
    public Report eraseOwner(String owner) {
        return relaxed(() -> eraseOwnerNow(owner));
    }

    private Report eraseOwnerNow(String owner) {
        Map<String, Object> row = jdbc.queryForMap(
                """
                WITH conv AS (SELECT conv_id FROM conversations WHERE owner = ?),
                fb AS (
                    DELETE FROM feedback WHERE msg_id IN (SELECT msg_id FROM messages WHERE conv_id IN (SELECT conv_id FROM conv)) RETURNING 1),
                msg AS (DELETE FROM messages WHERE conv_id IN (SELECT conv_id FROM conv) RETURNING 1)
                SELECT (SELECT count(*) FROM fb) AS feedback, (SELECT count(*) FROM msg) AS messages
                """,
                owner);
        int conversations = jdbc.update("DELETE FROM conversations WHERE owner = ?", owner);
        return new Report(((Number) row.get("feedback")).intValue(), ((Number) row.get("messages")).intValue(), conversations);
    }

    public Report eraseConversation(String convId) {
        return relaxed(() -> eraseConversationNow(convId));
    }

    private Report eraseConversationNow(String convId) {
        Map<String, Object> row = jdbc.queryForMap(
                """
                WITH fb AS (
                    DELETE FROM feedback WHERE msg_id IN (SELECT msg_id FROM messages WHERE conv_id = ?) RETURNING 1),
                msg AS (DELETE FROM messages WHERE conv_id = ? RETURNING 1)
                SELECT (SELECT count(*) FROM fb) AS feedback, (SELECT count(*) FROM msg) AS messages
                """,
                convId, convId);
        int conversations = jdbc.update("DELETE FROM conversations WHERE conv_id = ?", convId);
        return new Report(((Number) row.get("feedback")).intValue(), ((Number) row.get("messages")).intValue(), conversations);
    }
}
