package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.example.ragchat.chat.ChatMetrics;
import com.example.ragchat.chat.ChatResult;
import com.example.ragchat.config.AppProperties;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** The metrics route through the real admin guard: it is as closed as the other admin routes, and it speaks Prometheus text. */
class MetricsControllerTest {

    private static MockMvc mvc(String token, PrometheusMeterRegistry registry) {
        AdminAccess guard = new AdminAccess(new AppProperties(null, null, null, token, false, null, null, null, null, null, null));
        return MockMvcBuilders.standaloneSetup(new MetricsController(registry))
                .addMappedInterceptors(new String[] {"/v1/admin/**"}, guard)
                .build();
    }

    private static RequestPostProcessor from(String addr) {
        return req -> {
            req.setRemoteAddr(addr);
            return req;
        };
    }

    private static PrometheusMeterRegistry registryWithOneAnswer() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        new io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics().bindTo(registry);   // Spring Boot does this in the real app
        new ChatMetrics(registry).answered(new ChatResult("c", "m", "a", List.of(), false, false, true, 0.7, "ANSWER", "claude-x", 400, 10, 5));
        return registry;
    }

    @Test
    void withTheRightTokenItReturnsPrometheusText() throws Exception {
        var res = mvc("s3cret", registryWithOneAnswer())
                .perform(get("/v1/admin/metrics").header("X-Admin-Token", "s3cret").with(from("10.42.0.17")))
                .andReturn().getResponse();
        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(res.getContentType()).startsWith("text/plain");
        assertThat(res.getContentAsString()).contains("rag_chat_answers_total", "decision=\"ANSWER\"", "jvm_").doesNotContain("\"error\"");
    }

    @Test
    void withATokenConfiguredAMissingOrWrongOneIsRefusedAndNothingIsLeaked() throws Exception {
        MockMvc mvc = mvc("s3cret", registryWithOneAnswer());
        for (var req : List.of(get("/v1/admin/metrics"), get("/v1/admin/metrics").header("X-Admin-Token", "nope"))) {
            var res = mvc.perform(req.with(from("10.42.0.17"))).andReturn().getResponse();
            assertThat(res.getStatus()).isEqualTo(401);
            assertThat(res.getContentAsString()).doesNotContain("rag_chat");
        }
        // loopback does not bypass a configured token
        assertThat(mvc.perform(get("/v1/admin/metrics").with(from("127.0.0.1"))).andReturn().getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void withNoTokenOnlyLoopbackMayReadIt() throws Exception {
        MockMvc mvc = mvc("", registryWithOneAnswer());
        assertThat(mvc.perform(get("/v1/admin/metrics").with(from("127.0.0.1"))).andReturn().getResponse().getStatus()).isEqualTo(200);
        var other = mvc.perform(get("/v1/admin/metrics").with(from("10.42.0.17"))).andReturn().getResponse();
        assertThat(other.getStatus()).isEqualTo(403);
        assertThat(other.getContentAsString()).doesNotContain("rag_chat");
    }

    /** Stands for every other admin route: the metrics token must open none of them. */
    @org.springframework.web.bind.annotation.RestController
    static class OtherAdminRoutes {
        @org.springframework.web.bind.annotation.GetMapping("/v1/admin/stats")
        String stats() {
            return "stats";
        }

        @org.springframework.web.bind.annotation.PostMapping("/v1/admin/reindex")
        String reindex() {
            return "reindexed";
        }
    }

    private static MockMvc withScraper(String adminToken, String metricsToken) {
        AdminAccess guard = new AdminAccess(new AppProperties(
                null, null, null, adminToken, false, null, null, null, null, null, metricsToken));
        return MockMvcBuilders.standaloneSetup(new MetricsController(registryWithOneAnswer()), new OtherAdminRoutes())
                .addMappedInterceptors(new String[] {"/v1/admin/**"}, guard)
                .build();
    }

    private static int status(MockMvc mvc, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req)
            throws Exception {
        return mvc.perform(req.with(from("10.42.0.17"))).andReturn().getResponse().getStatus();
    }

    @Test
    void theMetricsTokenReadsTheMetricsAndNothingElse() throws Exception {
        MockMvc mvc = withScraper("s3cret", "scr4pe");
        assertThat(status(mvc, get("/v1/admin/metrics").header("Authorization", "Bearer scr4pe"))).isEqualTo(200);
        assertThat(status(mvc, get("/v1/admin/stats").header("Authorization", "Bearer scr4pe"))).isEqualTo(401);
        assertThat(status(mvc, post("/v1/admin/reindex").header("Authorization", "Bearer scr4pe"))).isEqualTo(401);
        assertThat(status(mvc, post("/v1/admin/reindex").header("X-Admin-Token", "scr4pe"))).isEqualTo(401);
        assertThat(status(mvc, get("/v1/admin/metrics").header("X-Admin-Token", "scr4pe"))).isEqualTo(401);
        assertThat(status(mvc, post("/v1/admin/reindex").header("X-Admin-Token", "s3cret"))).isEqualTo(200);  // the admin still can
    }

    @Test
    void aWrongOrBadlyFormedMetricsTokenIsRefused() throws Exception {
        MockMvc mvc = withScraper("s3cret", "scr4pe");
        for (String header : List.of("Bearer scr4pE", "Bearer scr4pe2", "Bearer ", "scr4pe", "Basic scr4pe", "Bearer s3cret")) {
            assertThat(status(mvc, get("/v1/admin/metrics").header("Authorization", header))).as(header).isEqualTo(401);
        }
    }

    @Test
    void withNoMetricsTokenAnEmptyBearerOpensNothing() throws Exception {
        MockMvc mvc = withScraper("s3cret", "");
        assertThat(status(mvc, get("/v1/admin/metrics").header("Authorization", "Bearer "))).isEqualTo(401);
    }

    @Test
    void theScraperWorksWhereNoAdminTokenIsSet() throws Exception {
        MockMvc mvc = withScraper("", "scr4pe");
        assertThat(status(mvc, get("/v1/admin/metrics").header("Authorization", "Bearer scr4pe"))).isEqualTo(200);
        assertThat(status(mvc, get("/v1/admin/stats").header("Authorization", "Bearer scr4pe"))).isEqualTo(403);
    }

    @Test
    void theApplicationYamlServesNoActuatorEndpointOnTheWeb() throws Exception {
        var props = new org.springframework.beans.factory.config.YamlPropertiesFactoryBean();
        props.setResources(new org.springframework.core.io.ClassPathResource("application.yml"));
        var p = props.getObject();
        // "exclude: *" removes every actuator endpoint from the web, so /actuator/** does not exist next to the guarded route
        assertThat(p.getProperty("management.endpoints.web.exposure.exclude")).isEqualTo("*");
        assertThat(p.getProperty("management.endpoints.web.exposure.include")).isNull();
        // ... and the discovery page ({"_links":...} at /actuator) is off too: with exposure alone it was still served (live check M2)
        assertThat(p.getProperty("management.endpoints.web.discovery.enabled")).isEqualTo("false");
    }

    @Test
    void theRequestTimerHasTheBucketsThatLetThe95thPercentileBeComputed() {
        var props = new org.springframework.beans.factory.config.YamlPropertiesFactoryBean();
        props.setResources(new org.springframework.core.io.ClassPathResource("application.yml"));
        // Without these there is a count and a sum for http_server_requests_seconds, and no percentile can be computed from it.
        assertThat(props.getObject().getProperty("management.metrics.distribution.slo.http.server.requests"))
                .isEqualTo("50ms,100ms,250ms,500ms,1s,2s,5s,10s,20s,30s");
    }
}
