package com.example.ragchat.web;

/** A request ran past its deadline and was stopped. Answered as HTTP 503 with Retry-After (see ApiExceptionHandler). */
public class RequestDeadlineException extends RuntimeException {

    public RequestDeadlineException(long deadlineMillis) {
        super("Request exceeded its deadline of " + deadlineMillis + " ms");
    }
}
