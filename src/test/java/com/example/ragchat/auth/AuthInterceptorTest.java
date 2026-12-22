package com.example.ragchat.auth;

import jakarta.servlet.DispatcherType;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.config.AuthProperties;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class AuthInterceptorTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef-test-secret";
    private static final Instant NOW = Instant.parse("2026-12-20T12:00:00Z");

    private static AuthProperties jwtOn() {
        return new AuthProperties("jwt", new AuthProperties.Jwt("HS256", SECRET, "", "https://idp.example", "rag-chat", 30, 4096));
    }

    private static String token(long exp, String sub) throws Exception {
        Base64.Encoder e = Base64.getUrlEncoder().withoutPadding();
        String h = e.encodeToString("{\"alg\":\"HS256\"}".getBytes(StandardCharsets.UTF_8));
        String p = e.encodeToString(("{\"sub\":\"" + sub + "\",\"iss\":\"https://idp.example\",\"aud\":\"rag-chat\",\"exp\":" + exp + "}")
                .getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return h + "." + p + "." + e.encodeToString(mac.doFinal((h + "." + p).getBytes(StandardCharsets.US_ASCII)));
    }

    private static AuthInterceptor interceptor() {
        return new AuthInterceptor(jwtOn(), () -> NOW);
    }

    private static MockHttpServletRequest post(String... authorization) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/v1/chat/sync");
        for (String a : authorization) {
            r.addHeader("Authorization", a);
        }
        return r;
    }

    @Test
    void withAuthenticationOffEveryRequestPasses() throws Exception {
        AuthInterceptor off = new AuthInterceptor(new AuthProperties("off", new AuthProperties.Jwt("HS256", "", "", "", "", 30, 4096)), () -> NOW);
        MockHttpServletResponse res = new MockHttpServletResponse();
        assertThat(off.preHandle(post(), res, null)).isTrue();
        assertThat(res.getStatus()).isEqualTo(200);
    }

    @Test
    void aMissingHeaderGets401WithAChallengeAndNoErrorCode() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        assertThat(interceptor().preHandle(post(), res, null)).isFalse();
        assertThat(res.getStatus()).isEqualTo(401);
        assertThat(res.getHeader("WWW-Authenticate")).isEqualTo("Bearer realm=\"rag-chat\"");
        assertThat(res.getContentAsString()).contains("sign in");
    }

    @Test
    void aValidTokenPassesAndTheOwnerIsPublishedToTheRequest() throws Exception {
        MockHttpServletRequest req = post("Bearer " + token(NOW.getEpochSecond() + 600, "user-42"));
        MockHttpServletResponse res = new MockHttpServletResponse();
        assertThat(interceptor().preHandle(req, res, null)).isTrue();
        assertThat(req.getAttribute(AuthInterceptor.OWNER_ATTRIBUTE)).isEqualTo(JwtVerifier.ownerOf("https://idp.example", "user-42"));
        assertThat(res.getStatus()).isEqualTo(200);
    }

    @Test
    void theSchemeIsCaseInsensitiveButNothingElseIsAccepted() throws Exception {
        String t = token(NOW.getEpochSecond() + 600, "u");
        assertThat(interceptor().preHandle(post("bearer " + t), new MockHttpServletResponse(), null)).isTrue();
        assertThat(interceptor().preHandle(post("BEARER " + t), new MockHttpServletResponse(), null)).isTrue();
        for (String bad : new String[] {"Basic " + t, "Token " + t, t, "Bearer", "Bearer ", "Bearer  " + t, "Bearer " + t + " extra", "Bearer\t" + t}) {
            MockHttpServletResponse res = new MockHttpServletResponse();
            assertThat(interceptor().preHandle(post(bad), res, null)).as(bad).isFalse();
            assertThat(res.getStatus()).isEqualTo(401);
        }
    }

    @Test
    void anExpiredOrForgedTokenGets401WithInvalidTokenAndTheTokenIsNeverEchoed() throws Exception {
        String expired = token(NOW.getEpochSecond() - 3600, "u");
        MockHttpServletResponse res = new MockHttpServletResponse();
        assertThat(interceptor().preHandle(post("Bearer " + expired), res, null)).isFalse();
        assertThat(res.getStatus()).isEqualTo(401);
        assertThat(res.getHeader("WWW-Authenticate")).contains("error=\"invalid_token\"");
        assertThat(res.getContentAsString()).doesNotContain(expired).doesNotContain("expired".toUpperCase()).contains("sign in again");
        String[] p = token(NOW.getEpochSecond() + 600, "u").split("\\.");
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        assertThat(interceptor().preHandle(post("Bearer " + p[0] + "." + p[1] + ".AAAA"), res2, null)).isFalse();
        assertThat(res2.getStatus()).isEqualTo(401);
    }

    @Test
    void twoAuthorizationHeadersAreRefusedEvenIfOneIsValid() throws Exception {
        String good = "Bearer " + token(NOW.getEpochSecond() + 600, "u");
        MockHttpServletResponse res = new MockHttpServletResponse();
        assertThat(interceptor().preHandle(post(good, good), res, null)).isFalse();
        assertThat(res.getStatus()).isEqualTo(401);
    }

    @Test
    void aBadModeOrWeakSecretStopsTheStart() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new AuthProperties("JTW", new AuthProperties.Jwt("HS256", SECRET, "", "", "", 30, 4096)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("'off' or 'jwt'");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new AuthInterceptor(
                        new AuthProperties("jwt", new AuthProperties.Jwt("HS256", "short", "", "", "", 30, 4096)), () -> NOW))
                .isInstanceOf(IllegalStateException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new AuthProperties("false", new AuthProperties.Jwt("HS256", "", "", "", "", 30, 4096)))
                .hasMessageContaining("quotes");   // what an unquoted `mode: off` in YAML turns into
        assertThat(new AuthProperties(" JWT ", new AuthProperties.Jwt("HS256", SECRET, "", "", "", 30, 4096)).jwtEnabled()).isTrue();
        assertThat(new AuthProperties(null, new AuthProperties.Jwt("HS256", "", "", "", "", 30, 4096)).jwtEnabled()).isFalse();
    }

    @Test
    void theReDispatchOfAFinishedStreamIsNotCheckedAgainButEveryOtherDispatchIs() throws Exception {
        Instant[] now = {NOW};
        AuthInterceptor interceptor = new AuthInterceptor(jwtOn(), () -> now[0]);
        MockHttpServletRequest req = post("Bearer " + token(NOW.getEpochSecond() + 60, "u"));
        assertThat(interceptor.preHandle(req, new MockHttpServletResponse(), null)).isTrue();

        now[0] = NOW.plusSeconds(3_600);                       // the token expired while the answer was streaming
        req.setDispatcherType(DispatcherType.ASYNC);
        MockHttpServletResponse res = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(req, res, null)).isTrue();
        assertThat(res.getContentAsString()).as("nothing appended to the stream").isEmpty();

        for (DispatcherType other : new DispatcherType[] {DispatcherType.REQUEST, DispatcherType.FORWARD, DispatcherType.ERROR, DispatcherType.INCLUDE}) {
            req.setDispatcherType(other);
            MockHttpServletResponse refused = new MockHttpServletResponse();
            assertThat(interceptor.preHandle(req, refused, null)).as(other.name()).isFalse();
            assertThat(refused.getStatus()).as(other.name()).isEqualTo(401);
        }
    }
}
