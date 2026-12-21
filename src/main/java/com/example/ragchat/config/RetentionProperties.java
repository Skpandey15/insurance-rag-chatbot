package com.example.ragchat.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * How long the stored conversation log is kept. The log holds REDACTED questions and answers, which chunks were used
 * and how long it took (the audit trail), plus thumbs-up/down feedback.
 *
 * <p>The default is a placeholder, not advice: the real period is a decision for the insurer's legal and compliance
 * people (it depends on the regulator, the state and what the log is used for).
 *
 * @param messageDays how many days a message (and its feedback) is kept; 0 keeps everything forever
 * @param batchSize   rows deleted per statement, so a purge never holds long locks
 * @param everyMinutes how often each instance tries a purge (only one runs at a time)
 * @param initialDelayMinutes wait this long after startup before the first try
 */
@ConfigurationProperties(prefix = "app.retention")
public record RetentionProperties(
        @DefaultValue("90") int messageDays,
        @DefaultValue("5000") int batchSize,
        @DefaultValue("60") int everyMinutes,
        @DefaultValue("5") int initialDelayMinutes) {}
