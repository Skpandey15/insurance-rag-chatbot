package com.example.ragchat.ingest;

/** Whether the index, as it would be after an update, is good enough to serve. */
public interface IndexCheck {

    /**
     * Runs on the calling thread inside the update's transaction: it sees the new documents, and nobody else does yet. So it
     * must only read, and do its reading on this thread. Throwing rejects the update too.
     */
    Verdict check();

    record Verdict(boolean passed, String summary) {}
}
