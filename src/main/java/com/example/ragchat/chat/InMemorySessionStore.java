package com.example.ragchat.chat;

import com.example.ragchat.config.AppProperties;
import com.example.ragchat.config.LimitsProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Single-instance session store with an idle TTL and a cap on live sessions. NOT suitable for several app
 * instances (use {@code app.session-store=postgres} there). The cap is soft: two requests creating a session at
 * the same moment can overshoot it by a few.
 */
@Component
@ConditionalOnProperty(name = "app.session-store", havingValue = "memory", matchIfMissing = true)
public class InMemorySessionStore implements SessionStore {

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Duration ttl;
    private final int maxSessions;

    public InMemorySessionStore(AppProperties props, LimitsProperties limits) {
        this.ttl = Duration.ofMinutes(props.chat().sessionTtlMinutes());
        this.maxSessions = limits.maxSessions();
    }

    @Override
    public Session getOrCreate(String conversationId) {
        Instant cutoff = Instant.now().minus(ttl);
        Session existing = sessions.get(conversationId);
        if (existing != null) {
            if (!existing.lastUsed().isBefore(cutoff)) {
                return existing;
            }
            sessions.remove(conversationId, existing); // idle past the TTL: start over
        }
        sessions.values().removeIf(s -> s.lastUsed().isBefore(cutoff));
        if (maxSessions > 0 && sessions.size() >= maxSessions) {
            throw new SessionLimitException(maxSessions);
        }
        return sessions.computeIfAbsent(conversationId, id -> new Session());
    }

    @Override
    public void remove(String conversationId) {
        sessions.remove(conversationId);
    }

    @Override
    public int removeByOwner(String owner) {
        int before = sessions.size();
        sessions.values().removeIf(s -> owner.equals(s.owner()));
        return before - sessions.size();
    }

    int size() {
        return sessions.size();
    }
}
