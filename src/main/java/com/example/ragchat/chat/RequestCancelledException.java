package com.example.ragchat.chat;

/**
 * Thrown inside a request's own thread once that thread has been interrupted, which is what the request deadline does. It
 * means "nobody is waiting for this answer any more": stop, and do not save a half-finished turn.
 */
public class RequestCancelledException extends RuntimeException {

    public RequestCancelledException() {
        super("The request was cancelled (deadline passed)");
    }
}
