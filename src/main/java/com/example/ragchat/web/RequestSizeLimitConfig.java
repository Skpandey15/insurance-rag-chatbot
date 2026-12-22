package com.example.ragchat.web;

import com.example.ragchat.config.LimitsProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Puts {@link RequestSizeLimitFilter} in front of every path. The order is just after Spring Boot's request-metrics filter
 * (HIGHEST_PRECEDENCE + 1), so a refused request is still counted in {@code http_server_requests} with status 413.
 */
@Configuration
public class RequestSizeLimitConfig {

    static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 10;

    @Bean
    public FilterRegistrationBean<RequestSizeLimitFilter> requestSizeLimit(LimitsProperties limits) {
        int max = limits.maxRequestBytes();
        FilterRegistrationBean<RequestSizeLimitFilter> bean = new FilterRegistrationBean<>(new RequestSizeLimitFilter(max));
        bean.addUrlPatterns("/*");
        bean.setOrder(ORDER);
        bean.setEnabled(max > 0);
        return bean;
    }
}
