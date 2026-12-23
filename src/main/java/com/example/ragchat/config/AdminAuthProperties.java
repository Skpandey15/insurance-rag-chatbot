package com.example.ragchat.config;

import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Who may call the operator endpoints ({@code /v1/admin/**}).
 *
 * <p>{@code mode=token} (the default) is one shared secret, or localhost only when none is set: it cannot say who did what.
 * {@code mode=jwt} requires each person's own bearer token from the identity provider, with a role in it; the shared token and
 * localhost then open nothing. Use RS256 with {@code jwt.jwks-url} for real people: with HS256 whoever holds the secret can
 * make a token for any name, which is for local trials only.
 *
 * @param rolesClaim   the claim holding the caller's roles, a list or a space-separated string; dots walk into objects
 *                     (Keycloak: {@code realm_access.roles})
 * @param operatorRole may do everything
 * @param viewerRole   may only read (GET)
 */
@ConfigurationProperties(prefix = "app.admin-auth")
public record AdminAuthProperties(
        @DefaultValue("token") String mode,
        @DefaultValue AuthProperties.Jwt jwt,
        @DefaultValue("roles") String rolesClaim,
        @DefaultValue("chatbot-operator") String operatorRole,
        @DefaultValue("chatbot-viewer") String viewerRole) {

    public AdminAuthProperties {
        mode = mode == null ? "token" : mode.strip().toLowerCase(Locale.ROOT);
        if (!mode.equals("token") && !mode.equals("jwt")) {
            throw new IllegalArgumentException("app.admin-auth.mode must be 'token' or 'jwt', not '" + mode + "'");
        }
        // Unchecked issuer or audience would let a token issued for something else open the operator endpoints.
        if (mode.equals("jwt") && (jwt.issuer().isBlank() || jwt.audience().isBlank())) {
            throw new IllegalArgumentException("app.admin-auth.mode=jwt needs app.admin-auth.jwt.issuer and .audience");
        }
        if (mode.equals("jwt") && (rolesClaim.isBlank() || operatorRole.isBlank())) {
            throw new IllegalArgumentException("app.admin-auth.mode=jwt needs app.admin-auth.roles-claim and .operator-role");
        }
    }

    public boolean jwtEnabled() {
        return "jwt".equals(mode);
    }
}
