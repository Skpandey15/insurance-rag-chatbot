package com.example.ragchat.web;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Where the admission limit applies: the endpoints that answer a question ({@code /v1/chat} and {@code /v1/chat/sync}), because
 * those are the ones that cost CPU. It is deliberately NOT applied to:
 * <ul>
 *   <li>the chat page ({@code /}), {@code /healthz} and {@code /readyz}: a saturated instance must still serve its page and
 *       answer its probes, or Kubernetes would restart a pod that is merely busy;
 *   <li>{@code /v1/admin/**}: the operator needs to see and fix an overloaded instance (it has its own guard);
 *   <li>{@code /v1/feedback}: one cheap insert, and it is already rate limited per client.
 * </ul>
 * A new endpoint that does retrieval must be added here: unlike the caller check this is not deny-by-default, because limiting a
 * cheap endpoint by the CPU cost of an expensive one would refuse requests that cost nothing.
 *
 * <p>It is a separate registration from {@link CustomerAccess} (which covers all of /v1 except admin) because the paths differ.
 * Order 2 puts it after the caller check (0) and the per-client rate limit (1). The paths are matched by the same rules Spring
 * uses to choose the controller, so spellings such as {@code /v1/%63hat/sync} or {@code /v1/chat;x=1/sync} are covered too.
 */
@Configuration
public class ChatAdmissionConfig implements WebMvcConfigurer {

    private final ChatAdmission admission;

    public ChatAdmissionConfig(ChatAdmission admission) {
        this.admission = admission;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new ChatAdmissionInterceptor(admission)).addPathPatterns("/v1/chat", "/v1/chat/**").order(2);
    }
}
