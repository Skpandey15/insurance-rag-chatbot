package com.example.ragchat.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Who may call the customer endpoints (POST /v1/chat, /v1/chat/sync, /v1/feedback). The admin endpoints have their own token.
 *
 * <p>{@code mode=off} (the default) leaves the endpoints open, as in the local demo and the k3d cluster. {@code mode=jwt}
 * requires {@code Authorization: Bearer <token>} and binds every conversation to the caller that opened it.
 *
 * <p>Signature checking and key handling are done by Nimbus JOSE + JWT (see {@code JwtVerifier}); the algorithm is fixed by
 * configuration and the token cannot choose it. The key is either one fixed key ({@code hmac-secret} or {@code public-key}) or,
 * for RS256, the identity provider's published key set at {@code jwks-url}, which is cached and re-read when the provider rotates keys.
 *
 * @param mode   off | jwt. Anything else fails the start (a typo must not silently leave the service open)
 * @param jwt    verifier settings, used only in jwt mode
 */
@ConfigurationProperties(prefix = "app.auth")
public record AuthProperties(@DefaultValue("off") String mode, @DefaultValue Jwt jwt) {

    public AuthProperties {
        mode = mode == null ? "off" : mode.strip().toLowerCase(java.util.Locale.ROOT);
        if (!mode.equals("off") && !mode.equals("jwt")) {
            throw new IllegalArgumentException("app.auth.mode must be 'off' or 'jwt', not '" + mode + "'"
                    + ("false".equals(mode) || "true".equals(mode) ? " (in a YAML file write \"off\" with quotes: unquoted off is the boolean false)" : ""));
        }
    }

    /**
     * @param algorithm        HS256 (shared secret) or RS256 (the identity provider's RSA public key). The token's own header
     *                         must name exactly this algorithm; it never chooses
     * @param hmacSecret       HS256 only: at least 32 bytes
     * @param publicKey        RS256 only: the PEM text of an RSA public key (BEGIN PUBLIC KEY), at least 2048 bits
     * @param issuer           required value of the {@code iss} claim; empty = not checked (not recommended)
     * @param audience         required member of the {@code aud} claim; empty = not checked (not recommended)
     * @param clockSkewSeconds leeway for exp, nbf and iat
     * @param maxTokenChars    longer tokens are refused before any parsing
     * @param jwksUrl          RS256 only, instead of {@code public-key}: where the identity provider publishes its keys (https; plain http only
     *                         for a loopback address, for tests). The URL comes from here and nowhere else: a token's own jku, jwk or x5u
     *                         header is never followed
     * @param jwksCacheSeconds how long a fetched key set is used before it is read again
     * @param jwksMinRefreshSeconds the shortest gap between two reads of the key set, however many tokens name an unknown key id
     *                         (a caller cannot make this service hammer the identity provider)
     */
    public record Jwt(
            @DefaultValue("HS256") String algorithm,
            @DefaultValue("") String hmacSecret,
            @DefaultValue("") String publicKey,
            @DefaultValue("") String issuer,
            @DefaultValue("") String audience,
            @DefaultValue("30") int clockSkewSeconds,
            @DefaultValue("4096") int maxTokenChars,
            @DefaultValue("") String jwksUrl,
            @DefaultValue("900") int jwksCacheSeconds,
            @DefaultValue("30") int jwksMinRefreshSeconds) {

        @ConstructorBinding
        public Jwt {}

        /** The settings that predate key sets: one fixed key, no JWKS URL. */
        public Jwt(String algorithm, String hmacSecret, String publicKey, String issuer, String audience, int clockSkewSeconds,
                int maxTokenChars) {
            this(algorithm, hmacSecret, publicKey, issuer, audience, clockSkewSeconds, maxTokenChars, "", 900, 30);
        }
    }

    public boolean jwtEnabled() {
        return "jwt".equals(mode);
    }
}
