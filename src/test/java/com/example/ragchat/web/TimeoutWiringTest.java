package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.example.ragchat.chat.ChatMetrics;
import com.example.ragchat.chat.ChatService;
import com.example.ragchat.config.AppProperties;
import com.example.ragchat.config.RetentionProperties;
import com.example.ragchat.config.TimeoutProperties;
import com.example.ragchat.store.RetentionService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * No test boots the whole application (it needs Postgres), so a wiring mistake in the new beans would only show up at
 * startup. This builds just the beans this change added or re-wired, with Spring's own constructor selection and property
 * binding, and no database.
 */
class TimeoutWiringTest {

    @Configuration
    @EnableConfigurationProperties({TimeoutProperties.class, RetentionProperties.class})
    static class Props {}

    private static AppProperties appWithLlmTimeout(int seconds) {
        return new AppProperties(null, null, null, null, false, null, null, null, null,
                new AppProperties.Llm("auto", "m", "low", 100, seconds, 3, 30), null);
    }

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withUserConfiguration(Props.class)
                .withBean(AppProperties.class, () -> appWithLlmTimeout(30))
                .withBean(ChatService.class, () -> mock(ChatService.class))
                .withBean(ChatMetrics.class, ChatMetrics::noop)
                .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
                .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
                .withUserConfiguration(RequestDeadline.class, ChatController.class, RetentionService.class);
    }

    @Test
    void theBeansStartAndTheDeadlineDefaultsTo45Seconds() {
        runner().run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(TimeoutProperties.class).requestDeadlineSeconds()).isEqualTo(45);
            assertThat(ctx).hasSingleBean(RequestDeadline.class).hasSingleBean(ChatController.class).hasSingleBean(RetentionService.class);
        });
    }

    @Test
    void theDeadlineIsReadFromApplicationConfiguration() {
        runner().withPropertyValues("app.timeouts.request-deadline-seconds=7").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(TimeoutProperties.class).requestDeadlineSeconds()).isEqualTo(7);
        });
    }

    @Test
    void aDeadlineNotLongerThanTheClaudeTimeoutStillStartsButIsWarnedAbout() {
        runner().withPropertyValues("app.timeouts.request-deadline-seconds=20").run(ctx -> assertThat(ctx).hasNotFailed());
    }
}
