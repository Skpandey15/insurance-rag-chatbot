package com.example.ragchat.ingest;

import org.springframework.stereotype.Component;

/** Whether this instance's last indexing pass had its update refused (the previous documents are then still being served). */
@Component
public class IndexStatus {

    private volatile String rejection;

    /** Why the last update was refused; null if it was not. */
    public String rejection() {
        return rejection;
    }

    void record(String reason) {
        rejection = reason;
    }
}
