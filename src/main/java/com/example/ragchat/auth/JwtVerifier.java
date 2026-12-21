package com.example.ragchat.auth;

import com.example.ragchat.config.AuthProperties;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Checks a JSON Web Token (RFC 7519, compact form) against ONE algorithm and ONE key that the operator configured.
 *
 * <p>What it refuses, each with a test: a token whose header names a different algorithm than the configured one (this covers
 * {@code none}, upper/lower-case variants of it, and "algorithm confusion", where an RS256 server is handed an HS256 token
 * signed with the public key); a bad or missing signature; a missing or past {@code exp}; a future {@code nbf} or {@code iat};
 * a wrong {@code iss} or {@code aud} when those are configured; a missing, empty, too long or control-character {@code sub};
 * a {@code crit} header (extensions we do not understand); duplicate keys in the header or payload (two parsers could read
 * them differently); tokens of the wrong shape, too long, or with characters outside the base64url alphabet.
 *
 * <p>The signature is compared in constant time. The key comes only from configuration: the {@code kid}, {@code jku},
 * {@code jwk} and {@code x5*} headers are never used to look up or fetch a key.
 *
 * <p>What it does not do: fetch or rotate keys (JWKS), check revocation, or support other algorithms. See the README.
 */
public final class JwtVerifier {

    /** A verified caller. {@code owner} is the stable, opaque id conversations are bound to (see {@link #ownerOf}). */
    public record Caller(String issuer, String subject, String owner) {}

    /** Why a token was refused. For logs only: the client is told nothing more than "invalid token". */
    public enum Failure {
        MALFORMED, TOO_LONG, BAD_HEADER, ALGORITHM_NOT_ALLOWED, BAD_SIGNATURE, BAD_PAYLOAD, EXPIRED, NOT_YET_VALID, WRONG_ISSUER,
        WRONG_AUDIENCE, BAD_SUBJECT
    }

    public record Result(Caller caller, Failure failure) {
        public boolean ok() {
            return caller != null;
        }
    }

    private static final Pattern BASE64URL = Pattern.compile("[A-Za-z0-9_-]+");
    private static final int MAX_SUBJECT_CHARS = 200;
    private static final int MIN_HMAC_SECRET_BYTES = 32;
    private static final int MIN_RSA_BITS = 2048;

    private final JsonMapper json = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    private final String algorithm;
    private final byte[] hmacKey;
    private final PublicKey publicKey;
    private final String issuer;
    private final String audience;
    private final long skewSeconds;
    private final int maxTokenChars;

    /** Fails the start (IllegalStateException) when the key material is missing or too weak: the service must not run open. */
    public JwtVerifier(AuthProperties.Jwt cfg) {
        this.algorithm = cfg.algorithm().strip();
        this.issuer = cfg.issuer().strip();
        this.audience = cfg.audience().strip();
        this.skewSeconds = Math.max(0, cfg.clockSkewSeconds());
        this.maxTokenChars = Math.max(64, cfg.maxTokenChars());
        switch (algorithm) {
            case "HS256" -> {
                this.hmacKey = cfg.hmacSecret().getBytes(StandardCharsets.UTF_8);
                this.publicKey = null;
                if (hmacKey.length < MIN_HMAC_SECRET_BYTES) {
                    throw new IllegalStateException(
                            "app.auth.jwt.hmac-secret must be at least " + MIN_HMAC_SECRET_BYTES + " bytes for HS256");
                }
            }
            case "RS256" -> {
                this.hmacKey = null;
                this.publicKey = parseRsaPublicKey(cfg.publicKey());
            }
            default -> throw new IllegalStateException("app.auth.jwt.algorithm must be HS256 or RS256, not '" + algorithm + "'");
        }
    }

    public Result verify(String token, Instant now) {
        if (token == null || token.isEmpty()) {
            return fail(Failure.MALFORMED);
        }
        if (token.length() > maxTokenChars) {
            return fail(Failure.TOO_LONG);
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()
                || !BASE64URL.matcher(parts[0]).matches() || !BASE64URL.matcher(parts[1]).matches() || !BASE64URL.matcher(parts[2]).matches()) {
            return fail(Failure.MALFORMED);   // note: an unsigned token ("alg":"none") has an empty third part and ends here
        }
        JsonNode header = parseObject(parts[0]);
        if (header == null) {
            return fail(Failure.BAD_HEADER);
        }
        if (header.has("crit")) {
            return fail(Failure.BAD_HEADER);
        }
        JsonNode alg = header.get("alg");
        if (alg == null || !alg.isString() || !algorithm.equals(alg.asString())) {
            return fail(Failure.ALGORITHM_NOT_ALLOWED);
        }
        byte[] signature;
        try {
            signature = Base64.getUrlDecoder().decode(parts[2]);
        } catch (IllegalArgumentException e) {
            return fail(Failure.MALFORMED);
        }
        byte[] signed = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
        if (!signatureValid(signed, signature)) {
            return fail(Failure.BAD_SIGNATURE);
        }
        // Only now is the payload trusted enough to be read.
        JsonNode p = parseObject(parts[1]);
        if (p == null) {
            return fail(Failure.BAD_PAYLOAD);
        }
        long nowSec = now.getEpochSecond();
        Long exp = numericDate(p.get("exp"));
        if (exp == null) {
            return fail(Failure.BAD_PAYLOAD);                       // exp is required: a token that never expires is refused
        }
        if (nowSec >= exp + skewSeconds) {
            return fail(Failure.EXPIRED);
        }
        if (p.has("nbf")) {
            Long nbf = numericDate(p.get("nbf"));
            if (nbf == null) {
                return fail(Failure.BAD_PAYLOAD);
            }
            if (nowSec + skewSeconds < nbf) {
                return fail(Failure.NOT_YET_VALID);
            }
        }
        if (p.has("iat")) {
            Long iat = numericDate(p.get("iat"));
            if (iat == null) {
                return fail(Failure.BAD_PAYLOAD);
            }
            if (nowSec + skewSeconds < iat) {
                return fail(Failure.NOT_YET_VALID);
            }
        }
        String iss = p.has("iss") && p.get("iss").isString() ? p.get("iss").asString() : "";
        if (p.has("iss") && !p.get("iss").isString()) {
            return fail(Failure.BAD_PAYLOAD);
        }
        if (!issuer.isEmpty() && !issuer.equals(iss)) {
            return fail(Failure.WRONG_ISSUER);
        }
        if (!audience.isEmpty() && !audienceMatches(p.get("aud"))) {
            return fail(Failure.WRONG_AUDIENCE);
        }
        JsonNode sub = p.get("sub");
        if (sub == null || !sub.isString() || !validSubject(sub.asString())) {
            return fail(Failure.BAD_SUBJECT);
        }
        return new Result(new Caller(iss, sub.asString(), ownerOf(iss, sub.asString())), null);
    }

    /**
     * The id a conversation is bound to: a hash of issuer and subject, so the database holds no email address or other
     * identifier the identity provider may have put in {@code sub}. It is stable (the same person gets the same value on
     * every login), which is what lets an operator erase all of one person's conversations; it is NOT anonymous: anyone who
     * can guess a {@code sub} (an email address, say) can compute it. 128 bits, hex.
     */
    public static String ownerOf(String issuer, String subject) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest((issuer + "|" + subject).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h, 0, 16);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);   // SHA-256 is mandatory in every JRE
        }
    }

    // ------------------------------------------------------------------ pieces

    private boolean signatureValid(byte[] signed, byte[] signature) {
        try {
            if (hmacKey != null) {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
                return MessageDigest.isEqual(mac.doFinal(signed), signature);          // constant time
            }
            Signature s = Signature.getInstance("SHA256withRSA");
            s.initVerify(publicKey);
            s.update(signed);
            return s.verify(signature);
        } catch (GeneralSecurityException | RuntimeException e) {
            return false;                                                               // a malformed signature is just invalid
        }
    }

    private JsonNode parseObject(String base64url) {
        try {
            byte[] raw = Base64.getUrlDecoder().decode(base64url);
            JsonNode n = json.readTree(new String(raw, StandardCharsets.UTF_8));
            return n != null && n.isObject() ? n : null;
        } catch (RuntimeException e) {   // bad base64, bad JSON, duplicate keys (Jackson's exceptions are unchecked)
            return null;
        }
    }

    /** exp, nbf and iat are "NumericDate": seconds since 1970, a JSON number. A string such as "9999999999" is refused. */
    private static Long numericDate(JsonNode n) {
        if (n == null || !n.isNumber()) {
            return null;
        }
        double d = n.asDouble();
        if (Double.isNaN(d) || Double.isInfinite(d) || d < 0 || d > 1e12) {
            return null;
        }
        return (long) Math.floor(d);
    }

    private boolean audienceMatches(JsonNode aud) {
        if (aud == null) {
            return false;
        }
        if (aud.isString()) {
            return audience.equals(aud.asString());
        }
        if (aud.isArray()) {
            for (JsonNode a : aud) {
                if (a.isString() && audience.equals(a.asString())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean validSubject(String sub) {
        if (sub.isBlank() || sub.length() > MAX_SUBJECT_CHARS) {
            return false;
        }
        for (int i = 0; i < sub.length(); i++) {
            if (Character.isISOControl(sub.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static RSAPublicKey parseRsaPublicKey(String pem) {
        if (pem == null || pem.isBlank()) {
            throw new IllegalStateException("app.auth.jwt.public-key (PEM) is required for RS256");
        }
        try {
            String body = pem.replace("-----BEGIN PUBLIC KEY-----", "").replace("-----END PUBLIC KEY-----", "").replaceAll("\\s", "");
            PublicKey key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(body)));
            RSAPublicKey rsa = (RSAPublicKey) key;
            if (rsa.getModulus().bitLength() < MIN_RSA_BITS) {
                throw new IllegalStateException("the RSA public key must be at least " + MIN_RSA_BITS + " bits");
            }
            return rsa;
        } catch (GeneralSecurityException | IllegalArgumentException | ClassCastException e) {
            throw new IllegalStateException("app.auth.jwt.public-key is not a valid PEM RSA public key (BEGIN PUBLIC KEY)", e);
        }
    }

    private static Result fail(Failure f) {
        return new Result(null, f);
    }

    /** For callers that want a plain Optional. */
    public Optional<Caller> callerOf(String token, Instant now) {
        return Optional.ofNullable(verify(token, now).caller());
    }
}
