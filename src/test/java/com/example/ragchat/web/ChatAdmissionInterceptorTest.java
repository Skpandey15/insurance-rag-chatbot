package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.auth.AuthInterceptor;
import com.example.ragchat.config.AuthProperties;
import com.example.ragchat.config.LimitsProperties;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.handler.MappedInterceptor;
import org.springframework.web.util.ServletRequestPathUtils;

/** What the interceptor does to one request, and which requests it applies to. */
class ChatAdmissionInterceptorTest {

    private static ChatAdmission gate(int limit, int retryAfter) {
        return new ChatAdmission(limit, 0, retryAfter, System::nanoTime, l -> {});
    }

    private static MockHttpServletRequest post(String path) {
        return new MockHttpServletRequest("POST", path);
    }

    @Test
    void aSaturatedServiceAnswers429WithRetryAfterAndAnHonestMessageAndTheRequestGoesNoFurther() throws Exception {
        ChatAdmission g = gate(1, 3);
        g.tryAdmit().orElseThrow();   // the one slot is taken
        ChatAdmissionInterceptor i = new ChatAdmissionInterceptor(g);

        MockHttpServletResponse res = new MockHttpServletResponse();
        boolean goesOn = i.preHandle(post("/v1/chat/sync"), res, null);

        assertThat(goesOn).as("false = the controller is never called, so no retrieval, embedding or database work").isFalse();
        assertThat(res.getStatus()).isEqualTo(429);
        assertThat(res.getHeader("Retry-After")).isEqualTo("3");
        assertThat(res.getContentType()).startsWith("application/json");
        assertThat(res.getContentAsString())
                .contains("busy")
                .contains("not processed")
                .as("the cause is load, not a broken database (the defect the first load test found)")
                .doesNotContainIgnoringCase("database")
                .doesNotContainIgnoringCase("unavailable");
    }

    @Test
    void anAdmittedRequestHoldsASlotUntilItIsCompletelyFinished() throws Exception {
        ChatAdmission g = gate(1, 1);
        ChatAdmissionInterceptor i = new ChatAdmissionInterceptor(g);
        MockHttpServletRequest req = post("/v1/chat/sync");

        assertThat(i.preHandle(req, new MockHttpServletResponse(), null)).isTrue();
        assertThat(g.inFlight()).isEqualTo(1);

        i.afterCompletion(req, new MockHttpServletResponse(), null, null);
        assertThat(g.inFlight()).as("released when the request completes").isZero();
        assertThat(i.preHandle(post("/v1/chat/sync"), new MockHttpServletResponse(), null)).isTrue();
    }

    @Test
    void theSlotIsReleasedWhenTheHandlerFailedToo() throws Exception {
        ChatAdmission g = gate(1, 1);
        ChatAdmissionInterceptor i = new ChatAdmissionInterceptor(g);
        MockHttpServletRequest req = post("/v1/chat/sync");
        i.preHandle(req, new MockHttpServletResponse(), null);

        i.afterCompletion(req, new MockHttpServletResponse(), null, new IllegalStateException("handler blew up"));

        assertThat(g.inFlight()).isZero();
    }

    @Test
    void theSecondPreHandleOfAStreamingRequestDoesNotTakeAnotherSlotAndTheSlotIsReleasedOnce() throws Exception {
        ChatAdmission g = gate(2, 1);
        ChatAdmissionInterceptor i = new ChatAdmissionInterceptor(g);
        MockHttpServletRequest req = post("/v1/chat");

        assertThat(i.preHandle(req, new MockHttpServletResponse(), null)).isTrue();   // first dispatch: takes the slot
        assertThat(i.preHandle(req, new MockHttpServletResponse(), null)).as("async re-dispatch of the same request").isTrue();
        assertThat(g.inFlight()).as("one request, one slot").isEqualTo(1);

        i.afterCompletion(req, new MockHttpServletResponse(), null, null);
        i.afterCompletion(req, new MockHttpServletResponse(), null, null);   // a second call finds nothing to release
        assertThat(g.inFlight()).isZero();
    }

    @Test
    void onlyAPostCostsASlot() throws Exception {
        ChatAdmission g = gate(1, 1);
        ChatAdmissionInterceptor i = new ChatAdmissionInterceptor(g);
        g.tryAdmit().orElseThrow();   // saturated

        MockHttpServletRequest get = new MockHttpServletRequest("GET", "/v1/chat");
        assertThat(i.preHandle(get, new MockHttpServletResponse(), null)).isTrue();   // Spring answers 405 for it, no work
        i.afterCompletion(get, new MockHttpServletResponse(), null, null);
        assertThat(g.inFlight()).as("the GET neither took nor released a slot").isEqualTo(1);
    }

    // ------------------------------------------------------------------ which requests it applies to

    private static List<MappedInterceptor> registered() {
        class Probe extends InterceptorRegistry {
            List<Object> all() {
                return getInterceptors();
            }
        }
        Probe registry = new Probe();
        new ChatAdmissionConfig(gate(8, 1)).addInterceptors(registry);
        return registry.all().stream().map(o -> (MappedInterceptor) o).toList();
    }

    private static boolean applies(String rawPath) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", rawPath);
        req.setRequestURI(rawPath);
        ServletRequestPathUtils.parseAndCache(req);
        List<MappedInterceptor> all = registered();
        assertThat(all).hasSize(1);
        return all.get(0).matches(req);
    }

    @Test
    void itAppliesToTheTwoChatEndpointsInEverySpellingSpringRoutesToThem() {
        for (String p : new String[] {"/v1/chat", "/v1/chat/sync", "/v1/%63hat", "/v1/%63hat/sync", "/v1/chat/%73ync",
                "/v1/chat;x=1/sync", "/v1/chat/sync;jsessionid=1", "/v1/chat;x=1"}) {
            assertThat(applies(p)).as(p).isTrue();
        }
    }

    @Test
    void itLeavesThePageTheProbesTheAdminEndpointsAndFeedbackAlone() {
        for (String p : new String[] {"/", "/index.html", "/healthz", "/readyz", "/v1/feedback", "/v1/admin/stats",
                "/v1/admin/reindex", "/v1/%61dmin/stats", "/v1/admin/conversations/abc"}) {
            assertThat(applies(p)).as(p).isFalse();
        }
    }

    @Test
    void itRunsAfterTheCallerCheckAndThePerClientRateLimit() {
        class Probe extends InterceptorRegistry {
            List<Object> all() {
                return getInterceptors();
            }
        }
        Probe registry = new Probe();
        new CustomerAccess(
                new AuthProperties("off", new AuthProperties.Jwt("HS256", "", "", "", "", 30, 4096)),
                new LimitsProperties(30, 10, false, true, 100, 8, 1500, 0, 8, 250, 1, 65536)).addInterceptors(registry);
        new ChatAdmissionConfig(gate(8, 1)).addInterceptors(registry);

        List<Class<?>> order = registry.all().stream()
                .map(o -> ((MappedInterceptor) o).getInterceptor().getClass())
                .<Class<?>>map(c -> c)
                .toList();

        assertThat(order).containsExactly(AuthInterceptor.class, RateLimitInterceptor.class, ChatAdmissionInterceptor.class);
    }
}
