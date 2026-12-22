package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.config.AuthProperties;
import com.example.ragchat.config.LimitsProperties;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.handler.MappedInterceptor;
import org.springframework.web.util.ServletRequestPathUtils;

/**
 * Which requests the customer checks apply to. The old servlet filter compared the raw URI with fixed strings, so
 * "/v1/%63hat/sync" and "/v1/chat;x=1/sync" reached the chat controller without being rate limited (shown on 2026-12-20).
 * These cases go through the same path matching Spring uses to pick the controller.
 */
class CustomerAccessTest {

    private static List<MappedInterceptor> registered() {
        CustomerAccess access = new CustomerAccess(
                new AuthProperties("off", new AuthProperties.Jwt("HS256", "", "", "", "", 30, 4096)),
                new LimitsProperties(30, 10, false, true, 100, 8, 1500, 0, 8, 250, 1, 65536));
        class Probe extends InterceptorRegistry {
            List<Object> all() {
                return getInterceptors();
            }
        }
        Probe registry = new Probe();
        access.addInterceptors(registry);
        return registry.all().stream().map(o -> (MappedInterceptor) o).toList();
    }

    /** True when BOTH customer checks (authentication and rate limit) would run for a POST to this raw request path. */
    private static boolean checked(String rawPath) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", rawPath);
        req.setRequestURI(rawPath);
        ServletRequestPathUtils.parseAndCache(req);
        List<MappedInterceptor> all = registered();
        assertThat(all).hasSize(2);
        return all.stream().allMatch(i -> i.matches(req));
    }

    @Test
    void theCustomerEndpointsAreChecked() {
        for (String p : new String[] {"/v1/chat", "/v1/chat/sync", "/v1/feedback"}) {
            assertThat(checked(p)).as(p).isTrue();
        }
    }

    @Test
    void encodedAndParameterisedSpellingsOfTheSamePathAreCheckedToo() {
        for (String p : new String[] {"/v1/%63hat", "/v1/%63hat/sync", "/v1/chat/%73ync", "/v1/%66eedback", "/v1/chat;x=1/sync",
                "/v1/chat/sync;jsessionid=1", "/v1/chat;x=1"}) {
            assertThat(checked(p)).as(p).isTrue();
        }
    }

    @Test
    void anythingElseUnderV1IsCheckedByDefaultSoANewEndpointIsNotForgotten() {
        for (String p : new String[] {"/v1/summary", "/v1/chat/history", "/v1/anything/at/all"}) {
            assertThat(checked(p)).as(p).isTrue();
        }
    }

    @Test
    void theAdminEndpointsKeepTheirOwnGuardAndTheProbesAndThePageStayOpen() {
        for (String p : new String[] {"/v1/admin/reindex", "/v1/admin/conversations/abc", "/v1/admin/owners/erase", "/v1/%61dmin/reindex"}) {
            assertThat(checked(p)).as(p).isFalse();
        }
        for (String p : new String[] {"/healthz", "/readyz", "/", "/index.html"}) {
            assertThat(checked(p)).as(p).isFalse();
        }
    }
}
