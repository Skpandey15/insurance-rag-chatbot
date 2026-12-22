package com.example.ragchat.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.ragchat.config.AppProperties;
import com.example.ragchat.config.LimitsProperties;
import org.junit.jupiter.api.Test;

class InMemorySessionStoreTest {

    private static InMemorySessionStore store(int ttlMinutes, int maxSessions) {
        AppProperties props = new AppProperties(
                null, null, null, null, false, null, null, null, new AppProperties.Chat(6, ttlMinutes, 1000), null, null);
        return new InMemorySessionStore(props, new LimitsProperties(30, 10, false, true, maxSessions, 8, 1500, 0, 8, 250, 1, 65536));
    }

    @Test
    void theSameIdReturnsTheSameSession() {
        InMemorySessionStore s = store(30, 10);
        assertThat(s.getOrCreate("a")).isSameAs(s.getOrCreate("a"));
        assertThat(s.getOrCreate("a")).isNotSameAs(s.getOrCreate("b"));
    }

    @Test
    void newConversationsAreRefusedOnceTheCapIsReachedButExistingOnesStillWork() {
        InMemorySessionStore s = store(30, 2);
        Session a = s.getOrCreate("a");
        s.getOrCreate("b");

        assertThatThrownBy(() -> s.getOrCreate("c")).isInstanceOf(SessionLimitException.class);
        assertThat(s.getOrCreate("a")).isSameAs(a);   // a customer already talking is not cut off
        assertThat(s.size()).isEqualTo(2);
    }

    @Test
    void idleSessionsExpireAndFreeTheirPlace() throws Exception {
        InMemorySessionStore s = store(0, 1);          // TTL of zero minutes: everything is idle right away
        Session first = s.getOrCreate("a");
        Thread.sleep(5);

        assertThat(s.getOrCreate("b")).isNotNull();    // "a" expired, so there is room even with a cap of 1
        Thread.sleep(5);
        assertThat(s.getOrCreate("a")).isNotSameAs(first); // an expired id starts over
    }

    @Test
    void aRemovedConversationStartsOverAndFreesItsPlace() {
        InMemorySessionStore s = store(30, 1);
        Session first = s.getOrCreate("a");
        s.remove("a");

        assertThat(s.size()).isZero();
        assertThat(s.getOrCreate("a")).isNotSameAs(first);
    }

    @Test
    void erasingACallerRemovesOnlyTheirLiveSessions() {
        InMemorySessionStore s = store(30, 10);
        s.getOrCreate("a").claim("alice");
        s.getOrCreate("b").claim("alice");
        s.getOrCreate("c").claim("bob");
        s.getOrCreate("d");                              // anonymous

        assertThat(s.removeByOwner("alice")).isEqualTo(2);
        assertThat(s.size()).isEqualTo(2);
        assertThat(s.removeByOwner("alice")).isZero();
    }
}
