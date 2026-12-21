package com.example.ragchat.web;

import com.example.ragchat.auth.AuthInterceptor;
import com.example.ragchat.config.AuthProperties;
import com.example.ragchat.config.LimitsProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Puts the customer-facing checks in front of every {@code /v1/**} handler except {@code /v1/admin/**} (which has its own
 * guard, {@link AdminAccess}): first who the caller is, then how often they may call.
 *
 * <p>Deny by default: an endpoint added under /v1 later is authenticated and rate limited without anyone remembering to
 * list it. The probes ({@code /healthz}, {@code /readyz}) and the chat page are outside /v1 and stay open.
 */
@Configuration
public class CustomerAccess implements WebMvcConfigurer {

    private final AuthInterceptor auth;
    private final RateLimitInterceptor rateLimit;

    public CustomerAccess(AuthProperties authProps, LimitsProperties limits) {
        this.auth = new AuthInterceptor(authProps);
        this.rateLimit = new RateLimitInterceptor(limits);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(auth).addPathPatterns("/v1/**").excludePathPatterns("/v1/admin/**").order(0);
        registry.addInterceptor(rateLimit).addPathPatterns("/v1/**").excludePathPatterns("/v1/admin/**").order(1);
    }
}
