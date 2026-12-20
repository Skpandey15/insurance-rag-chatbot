package com.example.ragchat.chat;

/**
 * Where conversation state lives. {@code InMemorySessionStore} is for one instance; {@code JdbcSessionStore}
 * keeps it in Postgres so any replica can serve any request and a restart does not forget a conversation.
 * Choose with {@code app.session-store} ({@code memory} or {@code postgres}).
 */
public interface SessionStore {

    /**
     * Returns the live session for this id, or a new empty one.
     *
     * @throws SessionLimitException when a new session is needed but the service is full
     */
    Session getOrCreate(String conversationId);

    /** Called after each exchange. In-memory stores hold the object already; shared stores write it out here. */
    default void save(String conversationId, Session session) {}

    /** Forgets one conversation now (a customer's deletion request). */
    default void remove(String conversationId) {}

    /** Forgets every live conversation of one signed-in caller (an erasure request). Returns how many. */
    default int removeByOwner(String owner) {
        return 0;
    }
}
