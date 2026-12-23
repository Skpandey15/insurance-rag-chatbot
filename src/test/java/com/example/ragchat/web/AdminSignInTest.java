package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.ragchat.config.AdminAuthProperties;
import com.example.ragchat.config.AppProperties;
import com.example.ragchat.config.AuthProperties;
import com.example.ragchat.store.AdminAuditRepository;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Personal sign-in on the operator endpoints: who gets in, with which role, and what is recorded. */
class AdminSignInTest {

    private static final String SECRET = "a-test-secret-that-is-at-least-32-bytes-long";
    private static final String ISSUER = "https://idp.example.test";

    private final List<String> recorded = new ArrayList<>();
    private final AdminAuditRepository audit = new AdminAuditRepository(null) {
        @Override
        public void record(String actor, String action, String detail, int status) {
            recorded.add(actor + " | " + action + " | " + detail + " | " + status);
        }
    };

    private static AppProperties app() {
        return new AppProperties(null, null, null, "shared-secret", false, null, null, null, null, null, "scrape-secret");
    }

    private static AuthProperties.Jwt keys(String issuer, String audience) {
        return new AuthProperties.Jwt("HS256", SECRET, "", issuer, audience, 30, 4096);
    }

    private AdminAccess guard() {
        return new AdminAccess(app(), new AdminAuthProperties("jwt", keys(ISSUER, "chatbot-admin"), "realm.roles",
                "chatbot-operator", "chatbot-viewer"), audit);
    }

    private static String token(String subject, String audience, long expiresIn, String... roles) {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder()
                    .issuer(ISSUER).subject(subject).audience(audience)
                    .expirationTime(Date.from(Instant.now().plusSeconds(expiresIn)))
                    .claim("realm", java.util.Map.of("roles", List.of(roles))).build());
            jwt.sign(new MACSigner(SECRET));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String operator() {
        return token("olga", "chatbot-admin", 60, "chatbot-operator");
    }

    private static String viewer() {
        return token("victor", "chatbot-admin", 60, "chatbot-viewer");
    }

    /** The status the caller ends up with: 200 when let in. */
    private int call(AdminAccess guard, String method, String header, String value) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(method, "/v1/admin/mode");
        req.setRemoteAddr("127.0.0.1");
        if (header != null) {
            req.addHeader(header, value);
        }
        MockHttpServletResponse res = new MockHttpServletResponse();
        Object handler = new Object();
        if (guard.preHandle(req, res, handler)) {
            guard.afterCompletion(req, res, handler, null);
        }
        return res.getStatus();
    }

    @Test
    void anOperatorReadsAndChangesAndIsRecordedByName() throws Exception {
        AdminAccess guard = guard();

        assertThat(call(guard, "GET", "Authorization", "Bearer " + operator())).isEqualTo(200);
        assertThat(call(guard, "PUT", "Authorization", "Bearer " + operator())).isEqualTo(200);
        assertThat(recorded).containsExactly("olga | GET /v1/admin/mode | null | 200", "olga | PUT /v1/admin/mode | null | 200");
    }

    @Test
    void aViewerOnlyReads() throws Exception {
        AdminAccess guard = guard();

        assertThat(call(guard, "GET", "Authorization", "Bearer " + viewer())).isEqualTo(200);
        for (String method : new String[] {"PUT", "POST", "DELETE"}) {
            assertThat(call(guard, method, "Authorization", "Bearer " + viewer())).as(method).isEqualTo(403);
        }
        assertThat(recorded).hasSize(1);
    }

    @Test
    void nothingButAPersonalTokenOpensIt() throws Exception {
        AdminAccess guard = guard();

        assertThat(call(guard, "GET", null, null)).isEqualTo(401);
        assertThat(call(guard, "GET", "X-Admin-Token", "shared-secret")).isEqualTo(401);   // not even from localhost
        assertThat(call(guard, "GET", "Authorization", "Bearer " + token("e", "chatbot-admin", -600, "chatbot-operator"))).isEqualTo(401);
        assertThat(call(guard, "GET", "Authorization", "Bearer " + token("c", "chat-customers", 60, "chatbot-operator"))).isEqualTo(401);
        assertThat(call(guard, "GET", "Authorization", "Bearer " + token("n", "chatbot-admin", 60))).isEqualTo(403);
        assertThat(recorded).isEmpty();
    }

    @Test
    void aBrokenAuditTableDoesNotStopAnOperator() throws Exception {
        AdminAccess guard = new AdminAccess(app(), new AdminAuthProperties("jwt", keys(ISSUER, "chatbot-admin"), "realm.roles",
                "chatbot-operator", ""), new AdminAuditRepository(null));   // every write throws

        assertThat(call(guard, "PUT", "Authorization", "Bearer " + operator())).isEqualTo(200);
    }

    @Test
    void signInNeedsAnIssuerAnAudienceAndAKnownMode() {
        assertThatThrownBy(() -> new AdminAuthProperties("jwt", keys("", "chatbot-admin"), "roles", "op", "view"))
                .hasMessageContaining("issuer");
        assertThatThrownBy(() -> new AdminAuthProperties("jwt", keys(ISSUER, ""), "roles", "op", "view"))
                .hasMessageContaining("audience");
        assertThatThrownBy(() -> new AdminAuthProperties("sso", keys(ISSUER, "a"), "roles", "op", "view"))
                .hasMessageContaining("'token' or 'jwt'");
    }

    @Test
    void theSharedTokenModeRecordsThatItCannotSayWho() throws Exception {
        AdminAccess guard = new AdminAccess(app(), null, audit);

        assertThat(call(guard, "PUT", "X-Admin-Token", "shared-secret")).isEqualTo(200);
        assertThat(recorded).containsExactly("shared-token | PUT /v1/admin/mode | null | 200");
    }
}
