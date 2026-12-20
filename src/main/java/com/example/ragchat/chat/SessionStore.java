package com.example.ragchat.chat;

/**
 * Where conversation state lives. The design puts this in Redis so the chat service stays stateless
 * (any instance can serve any request). The MVP uses an in-memory implementation behind this interface;
 * swapping to Redis later does not touch the rest of the code.
 */
public interface SessionStore {
    Session getOrCreate(String conversationId);
}
