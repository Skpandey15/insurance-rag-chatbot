package com.example.ragchat.chat;

/** Thrown when a new conversation is refused because the service already holds its maximum number of live ones. */
public class SessionLimitException extends RuntimeException {

    public SessionLimitException(int max) {
        super("The service is at its limit of " + max + " live conversations");
    }
}
