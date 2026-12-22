package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class SecurityHeadersFilterTest {

    private static MockHttpServletResponse get(SecurityHeadersFilter filter, MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }

    private static String page() throws IOException {
        return new ClassPathResource("static/index.html").getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void thePolicyNamesTheScriptAndStyleThePageShipsWithAndNothingLooser() throws Exception {
        String html = page();
        String policy = new SecurityHeadersFilter(html).policy();

        String script = html.substring(html.indexOf("<script>") + 8, html.indexOf("</script>"));
        String hash = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(script.getBytes(StandardCharsets.UTF_8)));
        assertThat(policy).contains("script-src 'self' 'sha256-" + hash + "'").contains("style-src 'self' 'sha256-")
                .startsWith("default-src 'none'").doesNotContain("unsafe-inline").doesNotContain("unsafe-eval");
    }

    @Test
    void thePageHasNothingThePolicyWouldBlock() throws IOException {
        String html = page();

        assertThat(html).as("inline handlers and style attributes need unsafe-inline")
                .doesNotContainPattern("<[^>]+\\son[a-z]+\\s*=").doesNotContainPattern("<[^>]+\\sstyle\\s*=");
        assertThat(html).as("a script or style tag with attributes is not hashed")
                .doesNotContainPattern("<script\\s").doesNotContainPattern("<style\\s");
    }

    @Test
    void everyResponseCarriesTheHeadersAndApiAnswersAreNotCached() throws Exception {
        SecurityHeadersFilter filter = new SecurityHeadersFilter("<html></html>");

        MockHttpServletResponse home = get(filter, new MockHttpServletRequest("GET", "/"));
        assertThat(home.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(home.getHeader("X-Frame-Options")).isEqualTo("DENY");
        assertThat(home.getHeader("Content-Security-Policy")).contains("frame-ancestors 'none'");
        assertThat(home.getHeader("Cache-Control")).isNull();
        assertThat(home.getHeader("Strict-Transport-Security")).as("not over plain HTTP").isNull();

        assertThat(get(filter, new MockHttpServletRequest("POST", "/v1/chat/sync")).getHeader("Cache-Control")).isEqualTo("no-store");

        MockHttpServletRequest behindTls = new MockHttpServletRequest("GET", "/");
        behindTls.addHeader("X-Forwarded-Proto", "https");
        assertThat(get(filter, behindTls).getHeader("Strict-Transport-Security")).isEqualTo("max-age=31536000");
    }
}
