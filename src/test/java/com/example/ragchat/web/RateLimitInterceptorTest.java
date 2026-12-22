package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.auth.AuthInterceptor;
import com.example.ragchat.config.LimitsProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RateLimitInterceptorTest {

    private static LimitsProperties limits(int perMinute, int burst, boolean trustXff, boolean exemptLoopback) {
        return new LimitsProperties(perMinute, burst, trustXff, exemptLoopback, 100, 8, 1500, 0, 8, 250, 1, 65536);
    }

    private static MockHttpServletRequest post(String remote) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/v1/chat");
        r.setRemoteAddr(remote);
        return r;
    }

    private static MockHttpServletRequest postAs(String owner, String remote) {
        MockHttpServletRequest r = post(remote);
        r.setAttribute(AuthInterceptor.OWNER_ATTRIBUTE, owner);
        return r;
    }

    /** 200 when the request may continue, otherwise the status the interceptor wrote. */
    private static int call(RateLimitInterceptor i, MockHttpServletRequest req) throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        return i.preHandle(req, res, null) ? 200 : res.getStatus();
    }

    @Test
    void aClientOverTheLimitGets429WithRetryAfter() throws Exception {
        RateLimitInterceptor i = new RateLimitInterceptor(limits(60, 2, false, true));
        assertThat(call(i, post("10.0.0.5"))).isEqualTo(200);
        assertThat(call(i, post("10.0.0.5"))).isEqualTo(200);

        MockHttpServletResponse res = new MockHttpServletResponse();
        assertThat(i.preHandle(post("10.0.0.5"), res, null)).isFalse();
        assertThat(res.getStatus()).isEqualTo(429);
        assertThat(res.getHeader("Retry-After")).isNotNull();
        assertThat(res.getContentAsString()).contains("Too many requests");
    }

    @Test
    void otherClientsAndReadsAreNotAffected() throws Exception {
        RateLimitInterceptor i = new RateLimitInterceptor(limits(60, 1, false, true));
        assertThat(call(i, post("10.0.0.5"))).isEqualTo(200);
        assertThat(call(i, post("10.0.0.5"))).isEqualTo(429);
        assertThat(call(i, post("10.0.0.6"))).isEqualTo(200);
        for (int n = 0; n < 5; n++) {   // only POSTs are counted
            MockHttpServletRequest get = new MockHttpServletRequest("GET", "/v1/chat");
            get.setRemoteAddr("10.0.0.5");
            assertThat(call(i, get)).isEqualTo(200);
        }
    }

    @Test
    void loopbackCallersAreExemptOnlyWhenConfiguredAndNotBehindAProxy() throws Exception {
        RateLimitInterceptor exempt = new RateLimitInterceptor(limits(60, 1, false, true));
        for (int n = 0; n < 5; n++) {
            assertThat(call(exempt, post("127.0.0.1"))).isEqualTo(200);
        }
        MockHttpServletRequest viaProxy = post("127.0.0.1");
        viaProxy.addHeader("X-Forwarded-For", "203.0.113.9");
        assertThat(call(exempt, viaProxy)).isEqualTo(200);   // counted, first request
        MockHttpServletRequest again = post("127.0.0.1");
        again.addHeader("X-Forwarded-For", "203.0.113.9");
        assertThat(call(exempt, again)).isEqualTo(429);       // a forwarded header means it is not a local caller

        RateLimitInterceptor notExempt = new RateLimitInterceptor(limits(60, 1, false, false));
        assertThat(call(notExempt, post("127.0.0.1"))).isEqualTo(200);
        assertThat(call(notExempt, post("127.0.0.1"))).isEqualTo(429);
    }

    @Test
    void behindOurOwnProxyTheLastForwardedAddressIsTheClient() {
        MockHttpServletRequest r = post("10.42.0.3");
        r.addHeader("X-Forwarded-For", "6.6.6.6, 203.0.113.9"); // the first value is whatever the caller claimed
        assertThat(RateLimitInterceptor.clientKey(r, true)).isEqualTo("203.0.113.9");
        assertThat(RateLimitInterceptor.clientKey(r, false)).isEqualTo("10.42.0.3"); // not trusted: use the socket address
    }

    // ---------------------------------------------------------------- signed-in callers are counted by who they are

    @Test
    void aSignedInUserHasOneAllowanceNoMatterWhichAddressTheyUse() throws Exception {
        RateLimitInterceptor i = new RateLimitInterceptor(limits(60, 1, false, true));
        assertThat(call(i, postAs("alice", "10.0.0.5"))).isEqualTo(200);
        assertThat(call(i, postAs("alice", "10.0.0.99"))).isEqualTo(429);   // another address, same person
    }

    @Test
    void twoUsersBehindOneAddressDoNotShareAnAllowance() throws Exception {
        RateLimitInterceptor i = new RateLimitInterceptor(limits(60, 1, false, true));
        assertThat(call(i, postAs("alice", "10.0.0.5"))).isEqualTo(200);
        assertThat(call(i, postAs("bob", "10.0.0.5"))).isEqualTo(200);      // an office address is not one customer
        assertThat(call(i, postAs("alice", "10.0.0.5"))).isEqualTo(429);
    }

    @Test
    void aSignedInUserOnLoopbackIsStillCounted() throws Exception {
        RateLimitInterceptor i = new RateLimitInterceptor(limits(60, 1, false, true));
        assertThat(call(i, postAs("alice", "127.0.0.1"))).isEqualTo(200);
        assertThat(call(i, postAs("alice", "127.0.0.1"))).isEqualTo(429);
        assertThat(call(i, post("127.0.0.1"))).isEqualTo(200);              // an anonymous local caller stays exempt
    }

    @Test
    void anAddressAndAUserWithTheSameTextAreDifferentKeys() throws Exception {
        RateLimitInterceptor i = new RateLimitInterceptor(limits(60, 1, false, false));
        assertThat(call(i, post("10.0.0.5"))).isEqualTo(200);
        assertThat(call(i, postAs("10.0.0.5", "10.0.0.7"))).isEqualTo(200);
    }
}
