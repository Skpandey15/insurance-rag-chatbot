package com.example.ragchat.chat;

/** What the pipeline decided to do with a question, BEFORE any LLM call. Also the unit the eval scores. */
public enum Decision {
    /** Enough relevant source material found: generate a grounded answer. */
    ANSWER,
    /** Sensitive / account-specific: hand off to a human. */
    HANDOFF,
    /** Price quote request: we never quote. */
    QUOTE,
    /** Attempt to override the assistant's rules. */
    INJECTION,
    /** Nothing relevant in the documents: say so rather than guess. */
    NO_ANSWER
}
