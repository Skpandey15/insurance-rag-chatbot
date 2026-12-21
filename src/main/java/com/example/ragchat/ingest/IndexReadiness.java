package com.example.ragchat.ingest;

import org.springframework.stereotype.Component;

/**
 * Whether this instance has finished its startup indexing pass. {@code /readyz} waits for it, so a pod is not sent
 * traffic while the documents are still being indexed one by one (a half-built index answers "I don't have that" to
 * questions the corpus can answer).
 */
@Component
public class IndexReadiness {

    private volatile boolean startupIndexingDone;

    public boolean isDone() {
        return startupIndexingDone;
    }

    void markDone() {
        startupIndexingDone = true;
    }
}
