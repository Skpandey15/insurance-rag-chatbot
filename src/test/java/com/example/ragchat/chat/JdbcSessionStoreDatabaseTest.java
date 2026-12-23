package com.example.ragchat.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.ragchat.config.AppProperties;
import com.example.ragchat.config.LimitsProperties;
import com.example.ragchat.llm.Turn;
import com.example.ragchat.testdb.RealDatabase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Conversation memory shared by all copies of the service, on a real database. */
class JdbcSessionStoreDatabaseTest {

    static RealDatabase db;

    @BeforeAll
    static void start() {
        db = RealDatabase.create();
    }

    @AfterAll
    static void stop() {
        if (db != null) {
            db.close();
        }
    }

    @BeforeEach
    void empty() {
        db.jdbc().execute("TRUNCATE sessions");
    }

    private static JdbcSessionStore copy(int maxSessions) {
        AppProperties props = new AppProperties(null, null, null, null, false, null, null, null, new AppProperties.Chat(6, 30, 1000), null, null);
        return new JdbcSessionStore(db.jdbc(), props,
                new LimitsProperties(0, 10, false, true, maxSessions, 8, 1500, 0, 8, 1000, 1, 65536));
    }

    @Test
    void whatOneCopySavesAnotherCopyReads() {
        Session session = new Session();
        session.setContext("ca", "Auto");
        session.addExchange("what about rental cars?", "up to $40 a day");
        copy(10).save("c1", session);

        Session read = copy(10).getOrCreate("c1");

        assertThat(read.state()).isEqualTo("CA");
        assertThat(read.product()).isEqualTo("auto");
        assertThat(read.recentTurns(10)).extracting(Turn::content).containsExactly("what about rental cars?", "up to $40 a day");
    }

    @Test
    void theOwnerOfAConversationIsNeverReplaced() {
        Session first = new Session();
        first.claim("alice");
        copy(10).save("c1", first);
        Session second = new Session();
        second.claim("mallory");
        copy(10).save("c1", second);

        assertThat(copy(10).getOrCreate("c1").owner()).isEqualTo("alice");
    }

    @Test
    void anExpiredConversationStartsAgain() {
        Session session = new Session();
        session.addExchange("q", "a");
        copy(10).save("c1", session);
        db.jdbc().update("UPDATE sessions SET updated_at = now() - interval '31 minutes'");

        assertThat(copy(10).getOrCreate("c1").hasTurns()).isFalse();
    }

    @Test
    void theLimitOnLiveConversationsCountsAllCopies() {
        copy(1).save("c1", new Session());

        assertThatThrownBy(() -> copy(1).getOrCreate("c2")).isInstanceOf(SessionLimitException.class);
        assertThat(copy(1).getOrCreate("c1")).isNotNull();   // an existing one keeps working
    }
}
