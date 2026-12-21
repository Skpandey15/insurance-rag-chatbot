package com.example.ragchat.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.ragchat.auth.JwtVerifier.Failure;
import com.example.ragchat.config.AuthProperties;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class JwtVerifierTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef-test-secret";
    private static final Instant NOW = Instant.parse("2026-12-20T12:00:00Z");
    private static final long N = NOW.getEpochSecond();
    private static final String OK_PAYLOAD = "{\"sub\":\"user-42\",\"iss\":\"https://idp.example\",\"aud\":\"rag-chat\",\"exp\":" + (N + 600) + "}";

    private static KeyPair rsa;
    private static KeyPair otherRsa;

    @BeforeAll
    static void keys() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        rsa = g.generateKeyPair();
        otherRsa = g.generateKeyPair();
    }

    // ------------------------------------------------------------------ helpers

    private static String b64(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static byte[] hmac(String key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.US_ASCII));
    }

    private static String hs256(String headerJson, String payloadJson, String key) throws Exception {
        String signed = b64(headerJson) + "." + b64(payloadJson);
        return signed + "." + b64(hmac(key, signed));
    }

    private static String hs256(String payloadJson) throws Exception {
        return hs256("{\"alg\":\"HS256\",\"typ\":\"JWT\"}", payloadJson, SECRET);
    }

    private static String rs256(String payloadJson, KeyPair key) throws Exception {
        String signed = b64("{\"alg\":\"RS256\",\"typ\":\"JWT\"}") + "." + b64(payloadJson);
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(key.getPrivate());
        s.update(signed.getBytes(StandardCharsets.US_ASCII));
        return signed + "." + b64(s.sign());
    }

    private static String pem(KeyPair k) {
        String body = Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(k.getPublic().getEncoded());
        return "-----BEGIN PUBLIC KEY-----\n" + body + "\n-----END PUBLIC KEY-----\n";
    }

    private static JwtVerifier hsVerifier(String issuer, String audience, int skew) {
        return new JwtVerifier(new AuthProperties.Jwt("HS256", SECRET, "", issuer, audience, skew, 4096));
    }

    private static JwtVerifier hsVerifier() {
        return hsVerifier("https://idp.example", "rag-chat", 30);
    }

    private static JwtVerifier rsVerifier() {
        return new JwtVerifier(new AuthProperties.Jwt("RS256", "", pem(rsa), "https://idp.example", "rag-chat", 30, 4096));
    }

    private static Failure failure(JwtVerifier v, String token) {
        JwtVerifier.Result r = v.verify(token, NOW);
        assertThat(r.ok()).as("token should be refused").isFalse();
        return r.failure();
    }

    // ------------------------------------------------------------------ accepted

    @Test
    void aValidHs256TokenIsAccepted() throws Exception {
        JwtVerifier.Result r = hsVerifier().verify(hs256(OK_PAYLOAD), NOW);
        assertThat(r.ok()).isTrue();
        assertThat(r.caller().subject()).isEqualTo("user-42");
        assertThat(r.caller().issuer()).isEqualTo("https://idp.example");
        assertThat(r.caller().owner()).hasSize(32).matches("[0-9a-f]+").doesNotContain("user-42");
    }

    @Test
    void aValidRs256TokenIsAccepted() throws Exception {
        assertThat(rsVerifier().verify(rs256(OK_PAYLOAD, rsa), NOW).ok()).isTrue();
    }

    @Test
    void theOwnerIdIsStableAndDependsOnIssuerAndSubject() {
        assertThat(JwtVerifier.ownerOf("a", "x")).isEqualTo(JwtVerifier.ownerOf("a", "x"));
        assertThat(JwtVerifier.ownerOf("a", "x")).isNotEqualTo(JwtVerifier.ownerOf("b", "x"));
        assertThat(JwtVerifier.ownerOf("a", "x")).isNotEqualTo(JwtVerifier.ownerOf("a", "y"));
        assertThat(JwtVerifier.ownerOf("ab", "c")).isNotEqualTo(JwtVerifier.ownerOf("a", "bc"));   // the separator matters
    }

    @Test
    void audienceMayBeAnArrayAndKidAndOtherKeyHintsAreIgnored() throws Exception {
        String payload = "{\"sub\":\"u\",\"iss\":\"https://idp.example\",\"aud\":[\"other\",\"rag-chat\"],\"exp\":" + (N + 60) + "}";
        String header = "{\"alg\":\"HS256\",\"kid\":\"k1\",\"jku\":\"https://evil.example/keys\",\"x5u\":\"https://evil.example/c\"}";
        assertThat(hsVerifier().verify(hs256(header, payload, SECRET), NOW).ok()).isTrue();
    }

    @Test
    void issuerAndAudienceAreOnlyCheckedWhenConfigured() throws Exception {
        JwtVerifier open = hsVerifier("", "", 30);
        assertThat(open.verify(hs256("{\"sub\":\"u\",\"exp\":" + (N + 60) + "}"), NOW).ok()).isTrue();
    }

    // ------------------------------------------------------------------ the algorithm is the server's choice

    @Test
    void anUnsignedTokenIsRefusedInEveryCaseVariant() throws Exception {
        for (String alg : new String[] {"none", "None", "NONE", "nOnE"}) {
            String header = b64("{\"alg\":\"" + alg + "\",\"typ\":\"JWT\"}");
            String body = b64(OK_PAYLOAD);
            assertThat(failure(hsVerifier(), header + "." + body + ".")).isEqualTo(Failure.MALFORMED);                      // empty signature
            assertThat(failure(hsVerifier(), header + "." + body + "." + b64("x"))).isEqualTo(Failure.ALGORITHM_NOT_ALLOWED); // junk signature
            assertThat(failure(rsVerifier(), header + "." + body + ".")).isEqualTo(Failure.MALFORMED);
        }
    }

    @Test
    void otherAlgorithmsAndOtherSpellingsAreRefused() throws Exception {
        for (String alg : new String[] {"HS384", "HS512", "RS384", "ES256", "PS256", "hs256", "Hs256", ""}) {
            String t = hs256("{\"alg\":\"" + alg + "\"}", OK_PAYLOAD, SECRET);
            assertThat(failure(hsVerifier(), t)).as(alg).isEqualTo(Failure.ALGORITHM_NOT_ALLOWED);
        }
    }

    @Test
    void aHeaderWithoutAnAlgorithmOrWithANonStringOneIsRefused() throws Exception {
        assertThat(failure(hsVerifier(), hs256("{\"typ\":\"JWT\"}", OK_PAYLOAD, SECRET))).isEqualTo(Failure.ALGORITHM_NOT_ALLOWED);
        assertThat(failure(hsVerifier(), hs256("{\"alg\":256}", OK_PAYLOAD, SECRET))).isEqualTo(Failure.ALGORITHM_NOT_ALLOWED);
        assertThat(failure(hsVerifier(), hs256("{\"alg\":[\"HS256\"]}", OK_PAYLOAD, SECRET))).isEqualTo(Failure.ALGORITHM_NOT_ALLOWED);
    }

    @Test
    void anRs256TokenIsRefusedByAnHs256ServerAndTheOtherWayRound() throws Exception {
        assertThat(failure(hsVerifier(), rs256(OK_PAYLOAD, rsa))).isEqualTo(Failure.ALGORITHM_NOT_ALLOWED);
        assertThat(failure(rsVerifier(), hs256(OK_PAYLOAD))).isEqualTo(Failure.ALGORITHM_NOT_ALLOWED);
    }

    @Test
    void algorithmConfusionAnHs256TokenSignedWithThePublicKeyIsRefusedByAnRs256Server() throws Exception {
        // The classic attack: the public key is public, so sign an HS256 token with it as the secret and hope the server
        // picks the algorithm from the header. This server pins RS256 and refuses before it looks at any signature.
        for (String keyText : new String[] {pem(rsa), Base64.getEncoder().encodeToString(rsa.getPublic().getEncoded())}) {
            String forged = hs256("{\"alg\":\"HS256\"}", OK_PAYLOAD, keyText);
            assertThat(failure(rsVerifier(), forged)).isEqualTo(Failure.ALGORITHM_NOT_ALLOWED);
        }
    }

    // ------------------------------------------------------------------ signature

    @Test
    void aWrongKeyIsRefused() throws Exception {
        assertThat(failure(hsVerifier(), hs256("{\"alg\":\"HS256\"}", OK_PAYLOAD, SECRET + "x"))).isEqualTo(Failure.BAD_SIGNATURE);
        assertThat(failure(rsVerifier(), rs256(OK_PAYLOAD, otherRsa))).isEqualTo(Failure.BAD_SIGNATURE);
    }

    @Test
    void aTamperedPayloadOrHeaderIsRefused() throws Exception {
        String[] p = hs256(OK_PAYLOAD).split("\\.");
        String evilPayload = b64(OK_PAYLOAD.replace("user-42", "admin"));
        assertThat(failure(hsVerifier(), p[0] + "." + evilPayload + "." + p[2])).isEqualTo(Failure.BAD_SIGNATURE);
        String evilHeader = b64("{\"alg\":\"HS256\",\"typ\":\"JWS\"}");
        assertThat(failure(hsVerifier(), evilHeader + "." + p[1] + "." + p[2])).isEqualTo(Failure.BAD_SIGNATURE);
    }

    @Test
    void aTruncatedOrExtendedSignatureIsRefused() throws Exception {
        String t = hs256(OK_PAYLOAD);
        assertThat(failure(hsVerifier(), t.substring(0, t.length() - 3))).isEqualTo(Failure.BAD_SIGNATURE);
        assertThat(failure(hsVerifier(), t + "AAAA")).isEqualTo(Failure.BAD_SIGNATURE);
        String r = rs256(OK_PAYLOAD, rsa);
        assertThat(failure(rsVerifier(), r.substring(0, r.length() - 10))).isEqualTo(Failure.BAD_SIGNATURE);
    }

    @Test
    void theSignatureIsCheckedBeforeAnyClaimIsTrusted() throws Exception {
        // An expired token with a bad signature must say "bad signature", not leak that its claims were readable.
        String expired = "{\"sub\":\"u\",\"iss\":\"https://idp.example\",\"aud\":\"rag-chat\",\"exp\":" + (N - 10_000) + "}";
        assertThat(failure(hsVerifier(), hs256("{\"alg\":\"HS256\"}", expired, "wrong-secret-wrong-secret-wrong-secret"))).isEqualTo(Failure.BAD_SIGNATURE);
    }

    // ------------------------------------------------------------------ time

    @Test
    void expiryHonoursTheClockSkewExactly() throws Exception {
        JwtVerifier v = hsVerifier("", "", 30);
        assertThat(v.verify(hs256("{\"sub\":\"u\",\"exp\":" + (N - 29) + "}"), NOW).ok()).isTrue();    // inside the leeway
        assertThat(failure(v, hs256("{\"sub\":\"u\",\"exp\":" + (N - 30) + "}"))).isEqualTo(Failure.EXPIRED);
        assertThat(failure(v, hs256("{\"sub\":\"u\",\"exp\":" + (N - 3600) + "}"))).isEqualTo(Failure.EXPIRED);
        JwtVerifier strict = hsVerifier("", "", 0);
        assertThat(strict.verify(hs256("{\"sub\":\"u\",\"exp\":" + (N + 1) + "}"), NOW).ok()).isTrue();
        assertThat(failure(strict, hs256("{\"sub\":\"u\",\"exp\":" + N + "}"))).isEqualTo(Failure.EXPIRED);
    }

    @Test
    void aTokenWithoutAUsableExpiryIsRefused() throws Exception {
        assertThat(failure(hsVerifier("", "", 30), hs256("{\"sub\":\"u\"}"))).isEqualTo(Failure.BAD_PAYLOAD);
        assertThat(failure(hsVerifier("", "", 30), hs256("{\"sub\":\"u\",\"exp\":\"" + (N + 600) + "\"}"))).isEqualTo(Failure.BAD_PAYLOAD);
        assertThat(failure(hsVerifier("", "", 30), hs256("{\"sub\":\"u\",\"exp\":null}"))).isEqualTo(Failure.BAD_PAYLOAD);
        assertThat(failure(hsVerifier("", "", 30), hs256("{\"sub\":\"u\",\"exp\":-1}"))).isEqualTo(Failure.BAD_PAYLOAD);
        assertThat(failure(hsVerifier("", "", 30), hs256("{\"sub\":\"u\",\"exp\":1e15}"))).isEqualTo(Failure.BAD_PAYLOAD);
        assertThat(failure(hsVerifier("", "", 30), hs256("{\"sub\":\"u\",\"exp\":true}"))).isEqualTo(Failure.BAD_PAYLOAD);
    }

    @Test
    void notBeforeAndIssuedAtInTheFutureAreRefusedBeyondTheSkew() throws Exception {
        JwtVerifier v = hsVerifier("", "", 30);
        assertThat(v.verify(hs256("{\"sub\":\"u\",\"exp\":" + (N + 600) + ",\"nbf\":" + (N + 29) + "}"), NOW).ok()).isTrue();
        assertThat(failure(v, hs256("{\"sub\":\"u\",\"exp\":" + (N + 600) + ",\"nbf\":" + (N + 31) + "}"))).isEqualTo(Failure.NOT_YET_VALID);
        assertThat(failure(v, hs256("{\"sub\":\"u\",\"exp\":" + (N + 600) + ",\"iat\":" + (N + 3600) + "}"))).isEqualTo(Failure.NOT_YET_VALID);
        assertThat(failure(v, hs256("{\"sub\":\"u\",\"exp\":" + (N + 600) + ",\"nbf\":\"soon\"}"))).isEqualTo(Failure.BAD_PAYLOAD);
    }

    // ------------------------------------------------------------------ issuer, audience, subject

    @Test
    void issuerMustMatchWhenConfigured() throws Exception {
        String other = "{\"sub\":\"u\",\"iss\":\"https://evil.example\",\"aud\":\"rag-chat\",\"exp\":" + (N + 600) + "}";
        String none = "{\"sub\":\"u\",\"aud\":\"rag-chat\",\"exp\":" + (N + 600) + "}";
        String notString = "{\"sub\":\"u\",\"iss\":7,\"aud\":\"rag-chat\",\"exp\":" + (N + 600) + "}";
        assertThat(failure(hsVerifier(), hs256(other))).isEqualTo(Failure.WRONG_ISSUER);
        assertThat(failure(hsVerifier(), hs256(none))).isEqualTo(Failure.WRONG_ISSUER);
        assertThat(failure(hsVerifier(), hs256(notString))).isEqualTo(Failure.BAD_PAYLOAD);
    }

    @Test
    void audienceMustContainTheConfiguredValue() throws Exception {
        String base = "{\"sub\":\"u\",\"iss\":\"https://idp.example\",\"exp\":" + (N + 600);
        assertThat(failure(hsVerifier(), hs256(base + ",\"aud\":\"someone-else\"}"))).isEqualTo(Failure.WRONG_AUDIENCE);
        assertThat(failure(hsVerifier(), hs256(base + ",\"aud\":[\"a\",\"b\"]}"))).isEqualTo(Failure.WRONG_AUDIENCE);
        assertThat(failure(hsVerifier(), hs256(base + "}"))).isEqualTo(Failure.WRONG_AUDIENCE);
        assertThat(failure(hsVerifier(), hs256(base + ",\"aud\":{\"x\":\"rag-chat\"}}"))).isEqualTo(Failure.WRONG_AUDIENCE);
        assertThat(failure(hsVerifier(), hs256(base + ",\"aud\":\"rag-chat-extra\"}"))).isEqualTo(Failure.WRONG_AUDIENCE);
    }

    @Test
    void theSubjectMustBeAPlainNonEmptyShortString() throws Exception {
        String head = "{\"iss\":\"https://idp.example\",\"aud\":\"rag-chat\",\"exp\":" + (N + 600);
        assertThat(failure(hsVerifier(), hs256(head + "}"))).isEqualTo(Failure.BAD_SUBJECT);
        assertThat(failure(hsVerifier(), hs256(head + ",\"sub\":\"\"}"))).isEqualTo(Failure.BAD_SUBJECT);
        assertThat(failure(hsVerifier(), hs256(head + ",\"sub\":\"   \"}"))).isEqualTo(Failure.BAD_SUBJECT);
        assertThat(failure(hsVerifier(), hs256(head + ",\"sub\":12}"))).isEqualTo(Failure.BAD_SUBJECT);
        assertThat(failure(hsVerifier(), hs256(head + ",\"sub\":\"" + "x".repeat(201) + "\"}"))).isEqualTo(Failure.BAD_SUBJECT);
        assertThat(failure(hsVerifier(), hs256(head + ",\"sub\":\"a\\nb\"}"))).isEqualTo(Failure.BAD_SUBJECT);
        assertThat(failure(hsVerifier(), hs256(head + ",\"sub\":\"a\\u0000b\"}"))).isEqualTo(Failure.BAD_SUBJECT);
        assertThat(hsVerifier().verify(hs256(head + ",\"sub\":\"" + "x".repeat(200) + "\"}"), NOW).ok()).isTrue();
    }

    // ------------------------------------------------------------------ shape

    @Test
    void headersWeDoNotUnderstandOrThatAreAmbiguousAreRefused() throws Exception {
        assertThat(failure(hsVerifier(), hs256("{\"alg\":\"HS256\",\"crit\":[\"exp\"]}", OK_PAYLOAD, SECRET))).isEqualTo(Failure.BAD_HEADER);
        assertThat(failure(hsVerifier(), hs256("[\"HS256\"]", OK_PAYLOAD, SECRET))).isEqualTo(Failure.BAD_HEADER);
        assertThat(failure(hsVerifier(), hs256("\"HS256\"", OK_PAYLOAD, SECRET))).isEqualTo(Failure.BAD_HEADER);
        assertThat(failure(hsVerifier(), hs256("not json at all", OK_PAYLOAD, SECRET))).isEqualTo(Failure.BAD_HEADER);
        // Two parsers could read duplicate keys differently (first wins versus last wins): refuse the ambiguity.
        assertThat(failure(hsVerifier(), hs256("{\"alg\":\"none\",\"alg\":\"HS256\"}", OK_PAYLOAD, SECRET))).isEqualTo(Failure.BAD_HEADER);
    }

    @Test
    void aSignedPayloadThatIsNotAnObjectOrHasDuplicateKeysIsRefused() throws Exception {
        assertThat(failure(hsVerifier(), hs256("[1,2,3]"))).isEqualTo(Failure.BAD_PAYLOAD);
        assertThat(failure(hsVerifier(), hs256("not json"))).isEqualTo(Failure.BAD_PAYLOAD);
        String dup = "{\"sub\":\"admin\",\"sub\":\"user-42\",\"iss\":\"https://idp.example\",\"aud\":\"rag-chat\",\"exp\":" + (N + 600) + "}";
        assertThat(failure(hsVerifier(), hs256(dup))).isEqualTo(Failure.BAD_PAYLOAD);
    }

    @Test
    void tokensOfTheWrongShapeAreRefused() throws Exception {
        JwtVerifier v = hsVerifier();
        String good = hs256(OK_PAYLOAD);
        String[] p = good.split("\\.");
        for (String bad : new String[] {null, "", " ", "a", "a.b", "a.b.c.d", "..", "a..c", ".b.c", "a.b.", p[0] + "." + p[1] + "." + p[2] + ".",
                "Bearer " + good, good + " ", " " + good, good.replace('.', ' '), p[0] + "." + p[1] + ".+/=",
                p[0] + "." + p[1] + ".+" + p[2].substring(1), p[0] + "=." + p[1] + "." + p[2], "\u00e9." + p[1] + "." + p[2]}) {
            assertThat(v.verify(bad, NOW).ok()).as("shape: " + bad).isFalse();
        }
    }

    @Test
    void anOverlongTokenIsRefusedBeforeAnyParsing() throws Exception {
        JwtVerifier v = new JwtVerifier(new AuthProperties.Jwt("HS256", SECRET, "", "", "", 30, 200));
        String big = hs256("{\"sub\":\"" + "x".repeat(400) + "\",\"exp\":" + (N + 60) + "}");
        assertThat(big.length()).isGreaterThan(200);
        assertThat(failure(v, big)).isEqualTo(Failure.TOO_LONG);
    }

    // ------------------------------------------------------------------ configuration fails closed

    @Test
    void weakOrMissingKeyMaterialStopsTheStart() throws Exception {
        assertThatThrownBy(() -> new JwtVerifier(new AuthProperties.Jwt("HS256", "short", "", "", "", 30, 4096)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("at least 32 bytes");
        assertThatThrownBy(() -> new JwtVerifier(new AuthProperties.Jwt("HS256", "", "", "", "", 30, 4096)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new JwtVerifier(new AuthProperties.Jwt("RS256", "", "", "", "", 30, 4096)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("public-key");
        assertThatThrownBy(() -> new JwtVerifier(new AuthProperties.Jwt("RS256", "", "-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----", "", "", 30, 4096)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new JwtVerifier(new AuthProperties.Jwt("RS256", "", "not a key", "", "", 30, 4096)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void anRsaKeyBelow2048BitsIsRefused() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(1024);
        KeyPair weak = g.generateKeyPair();
        assertThatThrownBy(() -> new JwtVerifier(new AuthProperties.Jwt("RS256", "", pem(weak), "", "", 30, 4096)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("2048");
    }

    @Test
    void onlyHs256AndRs256AreAvailableAndNoneIsNotAnAlgorithm() {
        for (String alg : new String[] {"none", "HS512", "ES256", "", "hs256"}) {
            assertThatThrownBy(() -> new JwtVerifier(new AuthProperties.Jwt(alg, SECRET, "", "", "", 30, 4096)))
                    .as(alg).isInstanceOf(IllegalStateException.class);
        }
    }
}
