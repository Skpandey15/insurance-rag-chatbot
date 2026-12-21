package com.example.ragchat.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * How long one request may take before the caller is told to try again. The database has its own, shorter limits (see
 * {@code spring.datasource.hikari.data-source-properties} in application.yml); this is the outer bound for the whole request,
 * including the Claude call and any step that has no limit of its own.
 *
 * @param requestDeadlineSeconds a chat request still running after this long is stopped and answered with HTTP 503 and
 *                               {@code Retry-After} (the streaming endpoint sends an {@code error} event instead). Must be
 *                               longer than {@code app.llm.timeout-seconds}, or every slow Claude answer is cut off. 0 = off
 */
@ConfigurationProperties(prefix = "app.timeouts")
public record TimeoutProperties(@DefaultValue("45") int requestDeadlineSeconds) {}
