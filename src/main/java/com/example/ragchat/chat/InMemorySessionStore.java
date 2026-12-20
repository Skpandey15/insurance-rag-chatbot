package com.example.ragchat.chat;

import com.example.ragchat.config.AppProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/** Single-instance session store with a TTL. NOT suitable for multiple app instances (use Redis there). */
@Component
public class InMemorySessionStore implements SessionStore {

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Duration ttl;

    public InMemorySessionStore(AppProperties props) {
        this.ttl = Duration.ofMinutes(props.chat().sessionTtlMinutes());
    }

    @Override
    public Session getOrCreate(String conversationId) {
        evictExpired();
        return sessions.computeIfAbsent(conversationId, id -> new Session());
    }

    private void evictExpired() {
        Instant cutoff = Instant.now().minus(ttl);
        sessions.values().removeIf(s -> s.lastUsed().isBefore(cutoff));
    }
}
