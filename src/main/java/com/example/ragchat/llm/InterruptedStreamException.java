package com.example.ragchat.llm;

/**
 * A model call that failed after the model had started answering. The tokens used up to then are billed, so they are
 * carried along for the daily budget. The output count is an estimate: the real one arrives only at the end of a stream.
 */
class InterruptedStreamException extends RuntimeException {

    private final long inputTokens;
    private final long estimatedOutputTokens;

    InterruptedStreamException(RuntimeException cause, long inputTokens, long estimatedOutputTokens) {
        super(cause.toString(), cause);
        this.inputTokens = inputTokens;
        this.estimatedOutputTokens = estimatedOutputTokens;
    }

    long tokens() {
        return inputTokens + estimatedOutputTokens;
    }
}
