package com.example.ragchat.store;

import java.sql.PreparedStatement;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Audit trail: who asked what (REDACTED), which chunks were used, how long it took. */
@Repository
public class ConversationRepository {

    private final JdbcTemplate jdbc;

    public ConversationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @param owner the signed-in caller's opaque id, or null when authentication is off */
    public void ensureConversation(String convId, String state, String product, String owner) {
        jdbc.update(
                "INSERT INTO conversations (conv_id, state, product, owner) VALUES (?, ?, ?, ?) ON CONFLICT (conv_id) DO NOTHING",
                convId, state, product, owner);
    }

    /** A stored conversation's owner; {@code owner} is null for one opened while authentication was off. */
    public record OwnerRef(String owner) {}

    /** Empty when there is no such conversation. */
    public java.util.Optional<OwnerRef> findOwner(String convId) {
        return jdbc.query("SELECT owner FROM conversations WHERE conv_id = ?", (rs, n) -> new OwnerRef(rs.getString(1)), convId)
                .stream().findFirst();
    }

    /** The owner of the conversation a message belongs to. Empty when there is no such message. */
    public java.util.Optional<OwnerRef> findOwnerOfMessage(String msgId) {
        return jdbc.query(
                        "SELECT c.owner FROM messages m JOIN conversations c ON c.conv_id = m.conv_id WHERE m.msg_id = ?",
                        (rs, n) -> new OwnerRef(rs.getString(1)), msgId)
                .stream().findFirst();
    }

    public void saveMessage(
            String msgId,
            String convId,
            String role,
            String contentRedacted,
            List<Long> chunkIds,
            String decision,
            String model,
            long inputTokens,
            long outputTokens,
            long latencyMs) {
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    """
                    INSERT INTO messages (msg_id, conv_id, role, content_redacted, retrieved_chunk_ids, decision,
                                          model, input_tokens, output_tokens, latency_ms)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """);
            ps.setString(1, msgId);
            ps.setString(2, convId);
            ps.setString(3, role);
            ps.setString(4, contentRedacted);
            ps.setArray(5, con.createArrayOf("bigint", chunkIds == null ? new Long[0] : chunkIds.toArray()));
            ps.setString(6, decision);
            ps.setString(7, model);
            ps.setInt(8, (int) inputTokens);
            ps.setInt(9, (int) outputTokens);
            ps.setInt(10, (int) latencyMs);
            return ps;
        });
    }

    public void saveFeedback(String msgId, int rating, String comment) {
        jdbc.update("INSERT INTO feedback (msg_id, rating, comment) VALUES (?, ?, ?)", msgId, rating, comment);
    }
}
