package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RequestIdFilterTest {

    private final RequestIdFilter filter = new RequestIdFilter();
    private final List<String> seenInside = new ArrayList<>();
    private final FilterChain chain = (req, res) -> seenInside.add(MDC.get("requestId"));

    private String run(MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response.getHeader("X-Request-Id");
    }

    private static MockHttpServletRequest with(String header) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat/sync");
        if (header != null) {
            request.addHeader("X-Request-Id", header);
        }
        return request;
    }

    @Test
    void aRequestGetsAnIdOnItsResponseAndItsLogLinesAndNoLonger() throws Exception {
        String id = run(with(null));
        assertThat(id).matches("[0-9a-f]{16}");
        assertThat(seenInside).containsExactly(id);
        assertThat(MDC.get("requestId")).isNull();
        assertThat(run(with(null))).isNotEqualTo(id);
    }

    @Test
    void aPlainIdFromAGatewayIsKept() throws Exception {
        assertThat(run(with("gw-7f3a.9b_2026"))).isEqualTo("gw-7f3a.9b_2026");
    }

    @Test
    void anythingElseACallerSendsIsReplacedSoItNeverReachesTheLog() throws Exception {
        for (String bad : List.of("short", "has a space in it", "forged\nINFO line", "path/../like", "x".repeat(65), "")) {
            assertThat(run(with(bad))).as(bad).matches("[0-9a-f]{16}");
        }
    }

    @Test
    void theAsyncReDispatchOfAStreamKeepsTheSameId() throws Exception {
        MockHttpServletRequest request = with(null);
        String first = run(request);
        request.setDispatcherType(DispatcherType.ASYNC);
        request.removeAttribute("org.springframework.web.filter.OncePerRequestFilter.FILTERED");
        String second = run(request);
        assertThat(second).isEqualTo(first);
        assertThat(seenInside).containsExactly(first, first);
    }

    @Test
    void theIdIsRemovedFromTheThreadEvenWhenTheRequestFails() {
        assertThatThrownBy(() -> filter.doFilter(with(null), new MockHttpServletResponse(), (req, res) -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(MDC.get("requestId")).isNull();
    }
}
