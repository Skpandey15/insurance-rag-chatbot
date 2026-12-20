package com.example.ragchat.guard;

public enum Intent {
    /** Normal question about products: goes through retrieval + generation. */
    PRODUCT_QUESTION,
    /** About a specific customer's claim/policy/complaint: must go to a human. */
    SENSITIVE_HANDOFF,
    /** Wants a price: we never quote. */
    QUOTE_REQUEST,
    /** Tries to override the assistant's rules. */
    PROMPT_INJECTION
}
