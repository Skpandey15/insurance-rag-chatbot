package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.config.LimitsProperties;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RateLimitFilterTest {

    private static LimitsProperties limits(int perMinute, int burst, boolean trustXff, boolean exemptLoopback) {
        return new LimitsProperties(perMinute, burst, trustXff, exemptLoopback, 100, 8, 1500, 0);
    }

    private static MockHttpServletRequest post(String path, String remote) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", path);
        r.setRemoteAddr(remote);
        return r;
    }

    private static int call(RateLimitFilter f, MockHttpServletRequest req) throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicInteger reached = new AtomicInteger();
        f.doFilter(req, res, new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest rq, jakarta.servlet.ServletResponse rs) {
                reached.incrementAndGet();
            }
        });
        return reached.get() == 1 ? 200 : res.getStatus();
    }

    @Test
    void aClientOverTheLimitGets429WithRetryAfter() throws Exception {
        RateLimitFilter f = new RateLimitFilter(limits(60, 2, false, true));
        assertThat(call(f, post("/v1/chat", "10.0.0.5"))).isEqualTo(200);
        assertThat(call(f, post("/v1/chat/sync", "10.0.0.5"))).isEqualTo(200);

        MockHttpServletResponse res = new MockHttpServletResponse();
        f.doFilter(post("/v1/chat", "10.0.0.5"), res, new MockFilterChain());
        assertThat(res.getStatus()).isEqualTo(429);
        assertThat(res.getHeader("Retry-After")).isNotNull();
        assertThat(res.getContentAsString()).contains("Too many requests");
    }

    @Test
    void otherClientsAndOtherEndpointsAreNotAffected() throws Exception {
        RateLimitFilter f = new RateLimitFilter(limits(60, 1, false, true));
        assertThat(call(f, post("/v1/chat", "10.0.0.5"))).isEqualTo(200);
        assertThat(call(f, post("/v1/chat", "10.0.0.5"))).isEqualTo(429);
        assertThat(call(f, post("/v1/chat", "10.0.0.6"))).isEqualTo(200);
        // admin routes and probes are never counted here
        for (int i = 0; i < 5; i++) {
            assertThat(call(f, post("/v1/admin/reindex", "10.0.0.5"))).isEqualTo(200);
            MockHttpServletRequest probe = new MockHttpServletRequest("GET", "/readyz");
            probe.setRemoteAddr("10.0.0.5");
            assertThat(call(f, probe)).isEqualTo(200);
        }
    }

    @Test
    void loopbackCallersAreExemptOnlyWhenConfiguredAndNotBehindAProxy() throws Exception {
        RateLimitFilter exempt = new RateLimitFilter(limits(60, 1, false, true));
        for (int i = 0; i < 5; i++) {
            assertThat(call(exempt, post("/v1/chat", "127.0.0.1"))).isEqualTo(200);
        }
        MockHttpServletRequest viaProxy = post("/v1/chat", "127.0.0.1");
        viaProxy.addHeader("X-Forwarded-For", "203.0.113.9");
        assertThat(call(exempt, viaProxy)).isEqualTo(200);   // counted, first request
        MockHttpServletRequest again = post("/v1/chat", "127.0.0.1");
        again.addHeader("X-Forwarded-For", "203.0.113.9");
        assertThat(call(exempt, again)).isEqualTo(429);       // a forwarded header means it is not a local caller

        RateLimitFilter notExempt = new RateLimitFilter(limits(60, 1, false, false));
        assertThat(call(notExempt, post("/v1/chat", "127.0.0.1"))).isEqualTo(200);
        assertThat(call(notExempt, post("/v1/chat", "127.0.0.1"))).isEqualTo(429);
    }

    @Test
    void behindOurOwnProxyTheLastForwardedAddressIsTheClient() {
        MockHttpServletRequest r = post("/v1/chat", "10.42.0.3");
        r.addHeader("X-Forwarded-For", "6.6.6.6, 203.0.113.9"); // the first value is whatever the caller claimed
        assertThat(RateLimitFilter.clientKey(r, true)).isEqualTo("203.0.113.9");
        assertThat(RateLimitFilter.clientKey(r, false)).isEqualTo("10.42.0.3"); // not trusted: use the socket address
    }
}
