package com.example.ragchat.auth;

import com.example.ragchat.config.AuthProperties;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.RateLimitReachedException;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.SignedJWT;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.text.ParseException;
import java.time.Instant;
import java.util.HashSet;
import java.util.Collections;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Checks a JSON Web Token (RFC 7519, compact form) against ONE algorithm that the operator configured, and either ONE configured key
 * or the identity provider's key set.
 *
 * <p>Two layers, on purpose. The cryptography and the key handling belong to Nimbus JOSE + JWT, a widely used and maintained library:
 * signature verification (HMAC compared in constant time, RSA), selecting the right key of a key set by {@code kid}, caching it and
 * re-reading it when the provider rotates its keys. The strictness in front of it is this class's own, because it is the policy of
 * this service and the library is more lenient: tokens of the wrong shape, too long, or with characters outside the base64url alphabet;
 * duplicate keys in the header or payload (two parsers could read them differently); a {@code crit} header; a header algorithm
 * other than the configured one (this covers {@code none}, its case variants, and "algorithm confusion", where an RS256 server is
 * handed an HS256 token signed with the public key); a missing or past {@code exp}; a future {@code nbf} or {@code iat}; a wrong
 * {@code iss} or {@code aud} when those are configured; a missing, empty, too long or control-character {@code sub}; an RSA key under
 * 2048 bits. Each has a test.
 *
 * <p>Keys come only from configuration. A token's {@code jku}, {@code jwk}, {@code x5u} and {@code x5c} headers are never used to find
 * or fetch a key: with a key set, the token's {@code kid} only chooses among the keys of the URL the operator configured.
 *
 * <p>What it does not do: check revocation, or support other algorithms (HS256, RS256 only). See the README.
 */
public final class JwtVerifier {

    /** A verified caller. {@code owner} is the stable, opaque id conversations are bound to (see {@link #ownerOf}). */
    /** {@code roles} is empty unless the verifier was told which claim holds them. */
    public record Caller(String issuer, String subject, String owner, Set<String> roles) {}

    /** Why a token was refused. For logs only: the client is told nothing more than "invalid token". */
    public enum Failure {
        MALFORMED, TOO_LONG, BAD_HEADER, ALGORITHM_NOT_ALLOWED, BAD_SIGNATURE, BAD_PAYLOAD, EXPIRED, NOT_YET_VALID, WRONG_ISSUER,
        WRONG_AUDIENCE, BAD_SUBJECT,
        /** The key set could not be read and none is cached: not the caller's fault, so the interceptor answers 503, not 401. */
        KEY_UNAVAILABLE
    }

    public record Result(Caller caller, Failure failure) {
        public boolean ok() {
            return caller != null;
        }
    }

    private static final Logger log = LoggerFactory.getLogger(JwtVerifier.class);
    private static final Pattern BASE64URL = Pattern.compile("[A-Za-z0-9_-]+");
    private static final int MAX_SUBJECT_CHARS = 200;
    private static final int MAX_KID_CHARS = 128;
    private static final int MIN_HMAC_SECRET_BYTES = 32;
    private static final int MIN_RSA_BITS = 2048;
    /** After the cache time is over and the provider cannot be reached, the last key set keeps being used for this long. */
    private static final long OUTAGE_TOLERANCE_MILLIS = 60 * 60 * 1000L;
    private static final long WARN_EVERY_NANOS = 10_000_000_000L;

    private final JsonMapper json = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    private final String algorithm;
    private final JWSVerifier fixedKeyVerifier;                                 // HS256, or RS256 with a configured key; null with a key set
    private final JWSVerificationKeySelector<SecurityContext> keySelector;      // RS256 with a key set; null otherwise
    private final String issuer;
    private final String audience;
    private final String rolesClaim;
    private final long skewSeconds;
    private final int maxTokenChars;
    private final AtomicBoolean keySetEverRead = new AtomicBoolean();   // distinguishes "unknown key id" from "never got the keys"
    private final AtomicLong lastKeySetWarning = new AtomicLong(System.nanoTime() - WARN_EVERY_NANOS);

    /** Fails the start (IllegalStateException) when the key material is missing or too weak: the service must not run open. */
    public JwtVerifier(AuthProperties.Jwt cfg) {
        this(cfg, (JwksRetriever) null, "");
    }

    /** A verifier that also reads the caller's roles from the named claim. */
    public static JwtVerifier readingRoles(AuthProperties.Jwt cfg, String rolesClaim) {
        return new JwtVerifier(cfg, (JwksRetriever) null, rolesClaim.strip());
    }

    /** For tests: the retriever that reads the key set (a real one is used when null). */
    JwtVerifier(AuthProperties.Jwt cfg, JwksRetriever retriever) {
        this(cfg, retriever, "");
    }

    private JwtVerifier(AuthProperties.Jwt cfg, JwksRetriever retriever, String rolesClaim) {
        this.rolesClaim = rolesClaim;
        this.algorithm = cfg.algorithm().strip();
        this.issuer = cfg.issuer().strip();
        this.audience = cfg.audience().strip();
        this.skewSeconds = Math.max(0, cfg.clockSkewSeconds());
        this.maxTokenChars = Math.max(64, cfg.maxTokenChars());
        String jwksUrl = cfg.jwksUrl() == null ? "" : cfg.jwksUrl().strip();
        switch (algorithm) {
            case "HS256" -> {
                if (!jwksUrl.isEmpty()) {
                    throw new IllegalStateException("app.auth.jwt.jwks-url is for RS256; HS256 uses hmac-secret");
                }
                byte[] hmacKey = cfg.hmacSecret().getBytes(StandardCharsets.UTF_8);
                if (hmacKey.length < MIN_HMAC_SECRET_BYTES) {
                    throw new IllegalStateException(
                            "app.auth.jwt.hmac-secret must be at least " + MIN_HMAC_SECRET_BYTES + " bytes for HS256");
                }
                try {
                    this.fixedKeyVerifier = new MACVerifier(hmacKey);
                } catch (JOSEException e) {
                    throw new IllegalStateException("app.auth.jwt.hmac-secret cannot be used for HS256: " + e.getMessage(), e);
                }
                this.keySelector = null;
            }
            case "RS256" -> {
                if (jwksUrl.isEmpty()) {
                    this.fixedKeyVerifier = new RSASSAVerifier(parseRsaPublicKey(cfg.publicKey()));
                    this.keySelector = null;
                } else {
                    if (cfg.publicKey() != null && !cfg.publicKey().isBlank()) {
                        throw new IllegalStateException("set either app.auth.jwt.public-key or app.auth.jwt.jwks-url, not both");
                    }
                    this.fixedKeyVerifier = null;
                    this.keySelector = keySetSelector(jwksUrl, cfg, retriever);
                }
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
        try {
            Base64.getUrlDecoder().decode(parts[2]);
        } catch (IllegalArgumentException e) {
            return fail(Failure.MALFORMED);
        }
        SignedJWT jwt;
        try {
            jwt = SignedJWT.parse(token);
        } catch (ParseException e) {
            return fail(Failure.BAD_HEADER);
        }
        Failure signatureProblem = checkSignature(jwt, header);
        if (signatureProblem != null) {
            return fail(signatureProblem);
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
        return new Result(new Caller(iss, sub.asString(), ownerOf(iss, sub.asString()), roles(p)), null);
    }

    /** The claim by its whole name first (some providers use a URL as the name), else dot by dot into nested objects. */
    private Set<String> roles(JsonNode payload) {
        if (rolesClaim.isEmpty()) {
            return Set.of();
        }
        JsonNode node = payload.get(rolesClaim);
        if (node == null) {
            node = payload;
            for (String part : rolesClaim.split("\\.")) {
                node = node == null ? null : node.get(part);
            }
        }
        Set<String> roles = new HashSet<>();
        if (node != null && node.isString()) {
            Collections.addAll(roles, node.asString().strip().split("\\s+"));
        } else if (node != null && node.isArray()) {
            node.forEach(role -> {
                if (role.isString()) {
                    roles.add(role.asString());
                }
            });
        }
        return Set.copyOf(roles);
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

    /** Null when the signature is valid, otherwise why not. */
    private Failure checkSignature(SignedJWT jwt, JsonNode header) {
        try {
            if (fixedKeyVerifier != null) {
                return jwt.verify(fixedKeyVerifier) ? null : Failure.BAD_SIGNATURE;
            }
            JsonNode kid = header.get("kid");
            if (kid == null || !kid.isString() || kid.asString().isEmpty() || kid.asString().length() > MAX_KID_CHARS) {
                return Failure.BAD_HEADER;   // with a key set the token must say which key signed it
            }
            List<? extends Key> candidates = keySelector.selectJWSKeys(jwt.getHeader(), null);
            for (Key key : candidates) {
                if (key instanceof RSAPublicKey rsa && rsa.getModulus().bitLength() >= MIN_RSA_BITS && jwt.verify(new RSASSAVerifier(rsa))) {
                    return null;
                }
            }
            return Failure.BAD_SIGNATURE;   // no key of that id, or none of them signed it
        } catch (RateLimitReachedException e) {
            // A token named a key id the cached set does not hold, and the set was read too recently to read it again. If keys were ever
            // read, this is just an unknown key (401, no new read: a caller cannot make us hammer the provider); if not, we have no keys.
            return keySetEverRead.get() ? Failure.BAD_SIGNATURE : Failure.KEY_UNAVAILABLE;
        } catch (KeySourceException e) {
            long now = System.nanoTime();
            long last = lastKeySetWarning.get();
            if (now - last >= WARN_EVERY_NANOS && lastKeySetWarning.compareAndSet(last, now)) {
                log.warn("The identity provider's key set could not be read and none is cached; tokens are refused with 503 until it can: {}",
                        e.getMessage());
            }
            return Failure.KEY_UNAVAILABLE;
        } catch (JOSEException | RuntimeException e) {
            return Failure.BAD_SIGNATURE;   // a malformed signature or key is just an invalid one
        }
    }

    private JWSVerificationKeySelector<SecurityContext> keySetSelector(String jwksUrl, AuthProperties.Jwt cfg, JwksRetriever retriever) {
        URL url = validatedKeySetUrl(jwksUrl);
        long cacheMillis = Math.max(1, cfg.jwksCacheSeconds()) * 1000L;
        long minRefreshMillis = Math.max(1, cfg.jwksMinRefreshSeconds()) * 1000L;
        if (minRefreshMillis >= cacheMillis) {
            throw new IllegalStateException("app.auth.jwt.jwks-min-refresh-seconds (" + cfg.jwksMinRefreshSeconds()
                    + ") must be less than app.auth.jwt.jwks-cache-seconds (" + cfg.jwksCacheSeconds() + ")");
        }
        JwksRetriever reader = retriever != null ? retriever : new JwksRetriever();
        com.nimbusds.jose.util.ResourceRetriever noting = u -> {
            com.nimbusds.jose.util.Resource r = reader.retrieveResource(u);
            keySetEverRead.set(true);
            return r;
        };
        JWKSource<SecurityContext> source = JWKSourceBuilder.<SecurityContext>create(url, noting)
                .cache(cacheMillis, 5_000)                  // how long a key set is used, and how long a thread waits for another one's read
                .refreshAheadCache(false)                   // no background thread: the first token after the cache time pays for the re-read
                .rateLimited(minRefreshMillis)              // an unknown key id triggers one re-read, but never more often than this
                .retrying(true)                             // one more try when a read fails
                .outageTolerant(OUTAGE_TOLERANCE_MILLIS)    // keep the last key set when the provider is down
                .build();
        return new JWSVerificationKeySelector<>(Set.of(JWSAlgorithm.RS256), source);
    }

    /** https only; plain http is accepted for a loopback address so tests and a local identity provider work. */
    private static URL validatedKeySetUrl(String text) {
        try {
            URI uri = new URI(text);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
            String host = uri.getHost();
            boolean loopback = host != null && (host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]"));
            if (host == null || uri.getUserInfo() != null || !(scheme.equals("https") || (scheme.equals("http") && loopback))) {
                throw new IllegalStateException("app.auth.jwt.jwks-url must be an https URL without credentials (http only for localhost)");
            }
            return uri.toURL();
        } catch (URISyntaxException | MalformedURLException | IllegalArgumentException e) {
            throw new IllegalStateException("app.auth.jwt.jwks-url is not a valid URL", e);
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
