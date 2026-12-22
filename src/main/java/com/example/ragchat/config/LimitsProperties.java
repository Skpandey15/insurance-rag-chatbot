package com.example.ragchat.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * How much one client, and the service as a whole, may use. Everything here protects memory, the Claude bill and
 * the other customers; none of it changes what an answer says.
 *
 * @param requestsPerMinute      sustained requests per client address on /v1/chat* and /v1/feedback; 0 turns it off
 * @param burst                  requests a client may send at once before the sustained rate applies
 * @param trustForwardedFor      read the client address from the LAST X-Forwarded-For value (the one our own proxy
 *                               appended). Turn on only behind a proxy you control; otherwise the header is spoofable
 * @param exemptLoopback         callers on the same machine (port-forward, scripts, tests) are not limited
 * @param maxSessions            new conversations are refused (HTTP 503) above this many live ones
 * @param maxConcurrentLlmCalls  Claude calls in flight at once, per instance; 0 = no limit
 * @param llmQueueWaitMillis     how long an extra request waits for a free slot before it gets search mode instead
 * @param dailyTokenBudget       input + output tokens per UTC day, all instances together; once spent every answer is search
 *                               mode until the next day; 0 = no limit
 * @param maxConcurrentChats     chat requests being answered at once, per instance (admission limit, see ChatAdmission). The
 *                               answer is CPU-bound (embedding + cross-encoder), so more in flight than the CPUs can run only adds
 *                               waiting; a request over the limit waits {@code chatQueueWaitMillis} and is then refused with
 *                               HTTP 429 before any work is done. 0 = no limit; a negative number is refused at startup (it
 *                               would otherwise be read as "no limit" and switch the protection off without anyone meaning to)
 * @param chatQueueWaitMillis    how long a chat request waits for a free slot before it is refused with 429 (default 1000, chosen by
 *                               the owner after the 250 ms / 1000 ms comparison in eval/load-test-2026-12-22/NOTES.md)
 * @param chatRetryAfterSeconds  the {@code Retry-After} value (whole seconds, at least 1) sent with that 429
 * @param maxRequestBytes        a request body larger than this is refused with HTTP 413 before it is parsed (see
 *                               RequestSizeLimitFilter). The longest question used is 1,000 characters and the longest comment
 *                               5,000, so 64 KiB leaves ample room. 0 = no limit; a negative number is refused at startup
 */
@ConfigurationProperties(prefix = "app.limits")
public record LimitsProperties(
        @DefaultValue("30") int requestsPerMinute,
        @DefaultValue("10") int burst,
        @DefaultValue("false") boolean trustForwardedFor,
        @DefaultValue("true") boolean exemptLoopback,
        @DefaultValue("10000") int maxSessions,
        @DefaultValue("8") int maxConcurrentLlmCalls,
        @DefaultValue("1500") int llmQueueWaitMillis,
        @DefaultValue("100000") long dailyTokenBudget,
        @DefaultValue("8") int maxConcurrentChats,
        @DefaultValue("1000") int chatQueueWaitMillis,
        @DefaultValue("1") int chatRetryAfterSeconds,
        @DefaultValue("65536") int maxRequestBytes) {

    /** Fails the start (the binder reports it under {@code app.limits}) instead of letting a typo turn the admission limit off. */
    public LimitsProperties {
        if (maxConcurrentChats < 0) {
            throw new IllegalArgumentException("app.limits.max-concurrent-chats is " + maxConcurrentChats
                    + ": use 0 to switch the chat admission limit off, or a positive number of chat requests answered at once."
                    + " A negative number is refused rather than read as 'off', so a mistake cannot remove the protection silently.");
        }
        if (maxRequestBytes < 0) {
            throw new IllegalArgumentException("app.limits.max-request-bytes is " + maxRequestBytes
                    + ": use 0 to switch the request size limit off, or a positive number of bytes.");
        }
    }
}
