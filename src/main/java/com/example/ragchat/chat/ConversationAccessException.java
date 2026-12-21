package com.example.ragchat.chat;

/** The caller is signed in, but the conversation (or message) belongs to someone else, or to nobody. HTTP 403. */
public class ConversationAccessException extends RuntimeException {
    public ConversationAccessException() {
        super("This conversation belongs to another user.");
    }
}
