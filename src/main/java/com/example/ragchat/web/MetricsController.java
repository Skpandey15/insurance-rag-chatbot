package com.example.ragchat.web;

import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The metrics, in the Prometheus text format, for the operator or a scraper. It lives under {@code /v1/admin} on purpose: that path
 * is guarded by {@link AdminAccess} (the admin token, or loopback when none is set) and is not routed by the ingress, so no second
 * guard has to be kept in step with the first. No actuator endpoint is served at all (see application.yml).
 */
@RestController
@RequestMapping("/v1/admin")
public class MetricsController {

    private final PrometheusMeterRegistry registry;

    public MetricsController(PrometheusMeterRegistry registry) {
        this.registry = registry;
    }

    @GetMapping(value = "/metrics", produces = "text/plain;version=0.0.4;charset=utf-8")
    public String metrics() {
        return registry.scrape();
    }
}
