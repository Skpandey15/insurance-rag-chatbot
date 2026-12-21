package com.example.ragchat.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.ragchat.auth.JwtVerifier.Failure;
import com.example.ragchat.config.AuthProperties;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * Tokens checked against the identity provider's key set (RS256 with {@code jwks-url}), using a stand-in provider on a loopback port and
 * keys generated here. No real identity provider was involved, so none of this says how a particular provider (Okta, Entra ID, Cognito,
 * Keycloak) lays out its key set; it says how THIS service behaves when it reads one.
 */
class JwksVerifierTest {

    private static final Instant NOW = Instant.parse("2026-12-20T12:00:00Z");
    private static final long N = NOW.getEpochSecond();
    private static final String PAYLOAD = "{\"sub\":\"user-42\",\"iss\":\"https://idp.example\",\"aud\":\"rag-chat\",\"exp\":" + (N + 600) + "}";

    private static KeyPair keyA;
    private static KeyPair keyB;
    private static KeyPair attacker;

    private final List<JwksIdpStub> stubs = new ArrayList<>();

    @BeforeAll
    static void keys() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        keyA = g.generateKeyPair();
        keyB = g.generateKeyPair();
        attacker = g.generateKeyPair();
    }

    @AfterEach
    void stopStubs() {
        stubs.forEach(JwksIdpStub::close);
    }

    // ------------------------------------------------------------------ helpers

    private JwksIdpStub idp() throws Exception {
        JwksIdpStub s = new JwksIdpStub();
        stubs.add(s);
        return s;
    }

    private static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String b64(String s) {
        return b64(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String rs256(String headerJson, String payloadJson, KeyPair key) throws Exception {
        String signed = b64(headerJson) + "." + b64(payloadJson);
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(key.getPrivate());
        s.update(signed.getBytes(StandardCharsets.US_ASCII));
        return signed + "." + b64(s.sign());
    }

    private static String token(String kid, KeyPair signer) throws Exception {
        return rs256("{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"" + kid + "\"}", PAYLOAD, signer);
    }

    private static String jwks(Object... kidAndKeyPairs) throws Exception {
        List<com.nimbusds.jose.jwk.JWK> keys = new ArrayList<>();
        for (int i = 0; i < kidAndKeyPairs.length; i += 2) {
            keys.add(new RSAKey.Builder((RSAPublicKey) ((KeyPair) kidAndKeyPairs[i + 1]).getPublic())
                    .keyID((String) kidAndKeyPairs[i]).keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256).build());
        }
        return new JWKSet(keys).toString();
    }

    private static AuthProperties.Jwt config(String url, int cacheSeconds, int minRefreshSeconds) {
        return new AuthProperties.Jwt("RS256", "", "", "https://idp.example", "rag-chat", 30, 4096, url, cacheSeconds, minRefreshSeconds);
    }

    private static JwtVerifier verifier(JwksIdpStub idp) {
        return new JwtVerifier(config(idp.jwksUrl(), 900, 30));
    }

    private static Failure failure(JwtVerifier v, String token) {
        JwtVerifier.Result r = v.verify(token, NOW);
        assertThat(r.ok()).as("token should be refused").isFalse();
        return r.failure();
    }

    // ------------------------------------------------------------------ accepted, and cached

    @Test
    void aTokenSignedByAKeyOfTheKeySetIsAcceptedAndTheSetIsReadOnce() throws Exception {
        JwksIdpStub idp = idp().serve(jwks("a", keyA, "b", keyB));
        JwtVerifier v = verifier(idp);

        var first = v.verify(token("a", keyA), NOW);
        assertThat(first.ok()).isTrue();
        assertThat(first.caller().subject()).isEqualTo("user-42");
        assertThat(v.verify(token("b", keyB), NOW).ok()).isTrue();
        for (int i = 0; i < 20; i++) {
            assertThat(v.verify(token("a", keyA), NOW).ok()).isTrue();
        }
        assertThat(idp.requests()).as("22 tokens, one read of the key set").isEqualTo(1);
    }

    @Test
    void nothingIsReadFromTheNetworkWhenTheVerifierIsBuilt() throws Exception {
        JwksIdpStub idp = idp().serve(jwks("a", keyA));
        verifier(idp);
        assertThat(idp.requests()).isZero();
    }

    @Test
    void theKeyIdDecidesWhichKeyMustHaveSignedTheToken() throws Exception {
        JwtVerifier v = verifier(idp().serve(jwks("a", keyA, "b", keyB)));
        assertThat(failure(v, token("a", keyB))).as("signed by B but names A").isEqualTo(Failure.BAD_SIGNATURE);
        assertThat(failure(v, token("b", keyA))).as("signed by A but names B").isEqualTo(Failure.BAD_SIGNATURE);
    }

    @Test
    void aTokenWithoutAKeyIdIsRefusedWhenAKeySetIsUsed() throws Exception {
        JwtVerifier v = verifier(idp().serve(jwks("a", keyA)));
        String noKid = rs256("{\"alg\":\"RS256\",\"typ\":\"JWT\"}", PAYLOAD, keyA);
        String emptyKid = rs256("{\"alg\":\"RS256\",\"kid\":\"\"}", PAYLOAD, keyA);
        String numberKid = rs256("{\"alg\":\"RS256\",\"kid\":7}", PAYLOAD, keyA);
        String longKid = rs256("{\"alg\":\"RS256\",\"kid\":\"" + "k".repeat(129) + "\"}", PAYLOAD, keyA);
        for (String t : List.of(noKid, emptyKid, numberKid, longKid)) {
            assertThat(failure(v, t)).isEqualTo(Failure.BAD_HEADER);
        }
    }

    @Test
    void theStrictChecksStillApplyAfterTheSignatureIsFound() throws Exception {
        JwtVerifier v = verifier(idp().serve(jwks("a", keyA)));
        String expired = rs256("{\"alg\":\"RS256\",\"kid\":\"a\"}", PAYLOAD.replace("\"exp\":" + (N + 600), "\"exp\":" + (N - 3600)), keyA);
        String wrongAudience = rs256("{\"alg\":\"RS256\",\"kid\":\"a\"}", PAYLOAD.replace("rag-chat", "someone-else"), keyA);
        String duplicateKey = rs256("{\"alg\":\"RS256\",\"kid\":\"a\",\"kid\":\"b\"}", PAYLOAD, keyA);
        assertThat(failure(v, expired)).isEqualTo(Failure.EXPIRED);
        assertThat(failure(v, wrongAudience)).isEqualTo(Failure.WRONG_AUDIENCE);
        assertThat(failure(v, duplicateKey)).isEqualTo(Failure.BAD_HEADER);
    }

    @Test
    void anHs256TokenSignedWithThePublicKeyIsStillRefusedAsAlgorithmConfusion() throws Exception {
        JwtVerifier v = verifier(idp().serve(jwks("a", keyA)));
        String signed = b64("{\"alg\":\"HS256\",\"kid\":\"a\"}") + "." + b64(PAYLOAD);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(keyA.getPublic().getEncoded(), "HmacSHA256"));
        assertThat(failure(v, signed + "." + b64(mac.doFinal(signed.getBytes(StandardCharsets.US_ASCII))))).isEqualTo(Failure.ALGORITHM_NOT_ALLOWED);
    }

    // ------------------------------------------------------------------ keys the token brings with it are never used

    @Test
    void aTokenCannotPointTheServiceAtAKeySetOfItsOwn() throws Exception {
        JwksIdpStub real = idp().serve(jwks("a", keyA));
        JwksIdpStub evil = idp().serve(jwks("a", attacker));
        JwtVerifier v = verifier(real);
        String jku = rs256("{\"alg\":\"RS256\",\"kid\":\"a\",\"jku\":\"" + evil.jwksUrl() + "\"}", PAYLOAD, attacker);
        String x5u = rs256("{\"alg\":\"RS256\",\"kid\":\"a\",\"x5u\":\"" + evil.url("/cert.pem") + "\"}", PAYLOAD, attacker);

        assertThat(failure(v, jku)).isEqualTo(Failure.BAD_SIGNATURE);
        assertThat(failure(v, x5u)).isEqualTo(Failure.BAD_SIGNATURE);
        assertThat(evil.requests()).as("the attacker's server was never contacted").isZero();
    }

    @Test
    void aKeyEmbeddedInTheTokenHeaderIsNotTrusted() throws Exception {
        JwtVerifier v = verifier(idp().serve(jwks("a", keyA)));
        String embedded = new RSAKey.Builder((RSAPublicKey) attacker.getPublic()).keyID("a").build().toString();
        String t = rs256("{\"alg\":\"RS256\",\"kid\":\"a\",\"jwk\":" + embedded + "}", PAYLOAD, attacker);
        assertThat(failure(v, t)).isEqualTo(Failure.BAD_SIGNATURE);
    }

    // ------------------------------------------------------------------ unknown key ids, and not hammering the provider

    @Test
    void manyTokensWithUnknownKeyIdsDoNotMakeTheServiceReadTheKeySetEachTime() throws Exception {
        JwksIdpStub idp = idp().serve(jwks("a", keyA));
        JwtVerifier v = verifier(idp);                       // at most one re-read every 30 seconds
        assertThat(v.verify(token("a", keyA), NOW).ok()).isTrue();

        for (int i = 0; i < 50; i++) {
            assertThat(failure(v, token("unknown-" + i, attacker))).as("an unknown key is a 401, not an outage").isEqualTo(Failure.BAD_SIGNATURE);
        }
        assertThat(idp.requests()).as("one read at the start; the 50 unknown ids caused no more than one extra").isLessThanOrEqualTo(2);
    }

    @Test
    void whenTheProviderRotatesItsKeysANewKeyIsPickedUpAndARetiredOneStopsWorking() throws Exception {
        JwksIdpStub idp = idp().serve(jwks("old", keyA));
        JwtVerifier v = new JwtVerifier(config(idp.jwksUrl(), 2, 1));   // cache 2 s, re-read at most once a second (production: 900 s and 30 s)
        assertThat(v.verify(token("old", keyA), NOW).ok()).isTrue();

        idp.serve(jwks("old", keyA, "new", keyB));                       // the provider publishes the new key next to the old one
        Thread.sleep(1_200);
        assertThat(v.verify(token("new", keyB), NOW).ok()).as("a token naming a key id not yet seen triggers a re-read").isTrue();
        assertThat(v.verify(token("old", keyA), NOW).ok()).as("both are valid during the overlap").isTrue();

        idp.serve(jwks("new", keyB));                                    // the old key is retired
        Thread.sleep(2_200);                                             // longer than the cache time
        assertThat(v.verify(token("new", keyB), NOW).ok()).isTrue();
        assertThat(failure(v, token("old", keyA))).as("a retired key is refused once the cached set has been replaced").isEqualTo(Failure.BAD_SIGNATURE);
    }

    // ------------------------------------------------------------------ the provider is slow, down, or wrong

    @Test
    void ifTheProviderGoesDownTheCachedKeysKeepWorking() throws Exception {
        JwksIdpStub idp = idp().serve(jwks("a", keyA));
        JwtVerifier v = new JwtVerifier(config(idp.jwksUrl(), 2, 1));
        assertThat(v.verify(token("a", keyA), NOW).ok()).isTrue();

        idp.answer(500, "boom");
        Thread.sleep(2_200);                                             // the cache time is over, so the next token tries to re-read and fails
        assertThat(v.verify(token("a", keyA), NOW).ok()).as("the last good key set is used during an outage").isTrue();
        assertThat(idp.requests()).isGreaterThan(1);
    }

    @Test
    void ifNoKeySetWasEverReadTheTokenIsNotTheProblemAndTheDownProviderIsNotHammered() throws Exception {
        JwksIdpStub idp = idp().answer(500, "boom");
        JwtVerifier v = verifier(idp);
        for (int i = 0; i < 20; i++) {
            // the first reads fail; once the re-read limit engages the refusal is immediate, and still "unavailable", never "your token is bad"
            assertThat(failure(v, token("a", keyA))).as("token " + i).isEqualTo(Failure.KEY_UNAVAILABLE);
        }
        assertThat(idp.requests()).as("20 tokens against a provider that is down: a handful of reads, not 20 or 40").isLessThanOrEqualTo(4);
    }

    @Test
    void aKeySetThatCannotBeReadIsAnOutageNotABadToken() throws Exception {
        String good = jwks("a", keyA);
        String goodButHuge = good.substring(0, good.length() - 1) + ",\"padding\":\"" + "x".repeat(JwksRetriever.MAX_BYTES + 1000) + "\"}";
        for (JwksIdpStub idp : List.of(
                idp().answer(404, "no"), idp().serve("not json"), idp().serve("{\"keys\":\"nope\"}"),
                idp().answer(404, good),         // a valid key set with the wrong status is not accepted
                idp().answer(500, good),
                idp().answer(204, good),
                idp().serve(goodButHuge))) {      // a valid key set above the size cap is not accepted either
            assertThat(failure(verifier(idp), token("a", keyA))).as(idp.jwksUrl()).isEqualTo(Failure.KEY_UNAVAILABLE);
        }
        assertThat(verifier(idp().serve(good)).verify(token("a", keyA), NOW).ok()).as("control: the same key set, served properly").isTrue();
    }

    @Test
    void aKeySetWithNoUsableKeyRefusesEveryTokenAsBadSignature() throws Exception {
        JwtVerifier v = verifier(idp().serve("{\"keys\":[]}"));
        assertThat(failure(v, token("a", keyA))).isEqualTo(Failure.BAD_SIGNATURE);
    }

    @Test
    void aRedirectFromTheKeySetUrlIsNotFollowed() throws Exception {
        JwksIdpStub idp = idp().serve(jwks("a", keyA)).redirectToElsewhere();
        assertThat(failure(verifier(idp), token("a", keyA))).isEqualTo(Failure.KEY_UNAVAILABLE);
        assertThat(idp.redirectTargetRequests()).as("the redirect target was never requested").isZero();
    }

    @Test
    void aSlowProviderIsGivenUpOnAtTheReadTimeout() throws Exception {
        JwksIdpStub idp = idp().serve(jwks("a", keyA)).delay(3_000);
        JwtVerifier v = new JwtVerifier(config(idp.jwksUrl(), 900, 30), new JwksRetriever(Duration.ofMillis(300), Duration.ofMillis(300)));
        long start = System.nanoTime();
        assertThat(failure(v, token("a", keyA))).isEqualTo(Failure.KEY_UNAVAILABLE);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("waited about 2 x 300 ms (one retry), not 3 s").isLessThan(Duration.ofMillis(2_500));
    }

    @Test
    void anRsaKeyBelow2048BitsInTheKeySetIsNotTrusted() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(1024);
        KeyPair weak = g.generateKeyPair();
        JwtVerifier v = verifier(idp().serve(jwks("weak", weak)));
        assertThat(failure(v, token("weak", weak))).isEqualTo(Failure.BAD_SIGNATURE);
    }

    // ------------------------------------------------------------------ what the interceptor tells the caller

    private static MockHttpServletResponse call(AuthInterceptor interceptor, String bearer) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/v1/chat/sync");
        req.addHeader("Authorization", "Bearer " + bearer);
        MockHttpServletResponse res = new MockHttpServletResponse();
        interceptor.preHandle(req, res, new Object());
        return res;
    }

    @Test
    void anOutageOfTheKeySetIsAnswered503WithRetryAfterNot401() throws Exception {
        AuthInterceptor interceptor = new AuthInterceptor(new AuthProperties("jwt", config(idp().answer(500, "boom").jwksUrl(), 900, 30)), () -> NOW);
        MockHttpServletResponse res = call(interceptor, token("a", keyA));
        assertThat(res.getStatus()).isEqualTo(503);
        assertThat(res.getHeader("Retry-After")).isEqualTo("5");
        assertThat(res.getHeader("WWW-Authenticate")).isNull();
        assertThat(res.getContentAsString()).doesNotContain("500").doesNotContain("127.0.0.1");
    }

    @Test
    void aBadTokenIsStill401WhileTheKeySetIsFine() throws Exception {
        AuthInterceptor interceptor = new AuthInterceptor(new AuthProperties("jwt", config(idp().serve(jwks("a", keyA)).jwksUrl(), 900, 30)), () -> NOW);
        assertThat(call(interceptor, token("a", attacker)).getStatus()).isEqualTo(401);
        assertThat(call(interceptor, token("a", keyA)).getStatus()).isEqualTo(200);
    }

    // ------------------------------------------------------------------ configuration that must stop the start

    @Test
    void aKeySetUrlThatIsNotSafeStopsTheStart() {
        for (String url : new String[] {"http://idp.example/jwks.json", "ftp://idp.example/jwks", "https://user:pass@idp.example/jwks", "file:///etc/passwd",
                "not a url", "https:///jwks", "http://169.254.169.254/latest/meta-data/"}) {
            assertThatThrownBy(() -> new JwtVerifier(config(url, 900, 30))).as(url).isInstanceOf(IllegalStateException.class).hasMessageContaining("jwks-url");
        }
        assertThat(new JwtVerifier(config("https://login.example.com/.well-known/jwks.json", 900, 30))).isNotNull();   // https is accepted, nothing is read yet
    }

    @Test
    void aKeySetCannotBeCombinedWithAFixedKeyOrWithHs256() {
        assertThatThrownBy(() -> new JwtVerifier(new AuthProperties.Jwt("RS256", "", "-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----", "", "", 30, 4096,
                "https://idp.example/jwks", 900, 30))).isInstanceOf(IllegalStateException.class).hasMessageContaining("not both");
        assertThatThrownBy(() -> new JwtVerifier(new AuthProperties.Jwt("HS256", "0123456789abcdef0123456789abcdef-test-secret", "", "", "", 30, 4096,
                "https://idp.example/jwks", 900, 30))).isInstanceOf(IllegalStateException.class).hasMessageContaining("RS256");
    }

    @Test
    void aRefreshLimitLongerThanTheCacheTimeStopsTheStartWithOurOwnNames() {
        assertThatThrownBy(() -> new JwtVerifier(config("https://idp.example/jwks", 30, 30)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("jwks-min-refresh-seconds").hasMessageContaining("jwks-cache-seconds");
    }
}
