package com.example.ragchat.chat;

/**
 * @param conversationId optional; omit on the first message and reuse the returned id afterwards
 * @param context        optional state/product selected by the customer (used as metadata filters)
 */
public record ChatRequest(String conversationId, String message, Context context) {

    public record Context(String state, String product) {}
}
