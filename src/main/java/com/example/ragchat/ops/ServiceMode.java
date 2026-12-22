package com.example.ragchat.ops;

import java.util.Locale;

/**
 * The kill switch. An operator can turn parts of the service off on every instance at once, without a deploy.
 */
public enum ServiceMode {
    /** Everything works as configured. */
    NORMAL,
    /** No model calls: answers are the search-mode passages. For a misbehaving model or a runaway bill. */
    SEARCH_ONLY,
    /** No answers at all: every question is sent to a representative. For wrong content in the documents. */
    HANDOFF_ONLY;

    /** @throws IllegalArgumentException for anything that is not one of the three names */
    public static ServiceMode parse(String value) {
        if (value != null) {
            for (ServiceMode mode : values()) {
                if (mode.name().equals(value.strip().toUpperCase(Locale.ROOT))) {
                    return mode;
                }
            }
        }
        throw new IllegalArgumentException("mode must be one of normal, search_only, handoff_only");
    }
}
