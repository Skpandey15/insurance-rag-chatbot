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
    private volatile Instant lastUsed = Instant.now();

    /** Rebuilds a session from stored state (used by shared stores such as {@link JdbcSessionStore}). */
    public static Session restore(List<Turn> storedTurns, String state, String product, String subject) {
        Session s = new Session();
        s.turns.addAll(storedTurns);
        s.state = state;
        s.product = product;
        s.subject = subject;
        return s;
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
