package com.example.ragchat.chat;

import com.example.ragchat.llm.Turn;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Conversation state for one chat. Holds REDACTED text only. */
public class Session {

    private final List<Turn> turns = new ArrayList<>();
    private String state;
    private String product;
    /** The latest question that stood on its own. Outlives the history window; see {@link FollowUpQuery}. REDACTED text. */
    private String subject;
    /** Opaque id of the signed-in caller who opened this conversation (see JwtVerifier#ownerOf); null when auth is off. */
    private String owner;
    private volatile Instant lastUsed = Instant.now();

    /** Rebuilds a session from stored state (used by shared stores such as {@link JdbcSessionStore}). */
    public static Session restore(List<Turn> storedTurns, String state, String product, String subject, String owner) {
        Session s = new Session();
        s.turns.addAll(storedTurns);
        s.state = state;
        s.product = product;
        s.subject = subject;
        s.owner = owner;
        return s;
    }

    public synchronized String owner() {
        return owner;
    }

    /** Binds a NEW conversation to its caller. The first claim wins and is never changed. */
    public synchronized void claim(String ownerId) {
        if (this.owner == null && ownerId != null && !ownerId.isBlank()) {
            this.owner = ownerId;
        }
    }

    public synchronized boolean hasTurns() {
        return !turns.isEmpty();
    }

    public synchronized String subject() {
        return subject;
    }

    /** Remembers the question that later pointer follow-ups ("what about it?") should be read against. */
    public synchronized void pinSubject(String question) {
        if (question != null && !question.isBlank()) {
            this.subject = question;
            touch();
        }
    }

    public synchronized List<Turn> recentTurns(int maxTurns) {
        int from = Math.max(0, turns.size() - maxTurns);
        return List.copyOf(turns.subList(from, turns.size()));
    }

    public synchronized void addExchange(String userText, String assistantText) {
        turns.add(new Turn("user", userText));
        turns.add(new Turn("assistant", assistantText));
        touch();
    }

    public synchronized void setContext(String state, String product) {
        if (state != null && !state.isBlank()) {
            this.state = state.trim().toUpperCase();
        }
        if (product != null && !product.isBlank()) {
            this.product = product.trim().toLowerCase();
        }
        touch();
    }

    public synchronized String state() {
        return state;
    }

    public synchronized String product() {
        return product;
    }

    public Instant lastUsed() {
        return lastUsed;
    }

    private void touch() {
        lastUsed = Instant.now();
    }
}
