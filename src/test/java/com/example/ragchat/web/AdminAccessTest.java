package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class AdminAccessTest {

    private static AdminAccess withToken(String token) {
        // (docsDir, evalFile, lexiconFile, adminToken, ingestOnStartup, retrieval, chunking, chat, llm)
        return new AdminAccess(new AppProperties(null, null, null, token, false, null, null, null, null, null, null));
    }

    @Test
    void withoutATokenOnlyLoopbackIsAllowed() {
        AdminAccess a = withToken("");
        assertThat(a.permits(null, "127.0.0.1")).isTrue();
        assertThat(a.permits(null, "0:0:0:0:0:0:0:1")).isTrue();
        assertThat(a.permits(null, "10.42.0.17")).isFalse();       // another pod
        assertThat(a.permits("anything", "10.42.0.17")).isFalse(); // a header means nothing when no token is configured
        assertThat(a.permits(null, null)).isFalse();
    }

    @Test
    void withATokenItMustMatchExactly() {
        AdminAccess a = withToken("s3cret");
        assertThat(a.permits("s3cret", "10.42.0.17")).isTrue();
        assertThat(a.permits("s3cre", "10.42.0.17")).isFalse();
        assertThat(a.permits("S3CRET", "10.42.0.17")).isFalse();
        assertThat(a.permits(null, "127.0.0.1")).isFalse(); // loopback no longer bypasses once a token exists
    }

    @Test
    void deniedCallsGetAnErrorStatusAndNoHandler() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/v1/admin/reindex");
        req.setRemoteAddr("10.42.0.17");
        MockHttpServletResponse res = new MockHttpServletResponse();
        assertThat(withToken("").preHandle(req, res, new Object())).isFalse();
        assertThat(res.getStatus()).isEqualTo(403);
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        assertThat(withToken("x").preHandle(req, res2, new Object())).isFalse();
        assertThat(res2.getStatus()).isEqualTo(401);
    }
}
