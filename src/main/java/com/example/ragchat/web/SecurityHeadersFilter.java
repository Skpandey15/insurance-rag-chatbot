package com.example.ragchat.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Browser protections on every response.
 *
 * <p>The Content-Security-Policy lets the page run exactly the script and style it ships with, named by their hashes, so
 * text that found its way into the page could not run as code. The hashes are computed from the page at start-up, so they
 * cannot fall out of step with it.
 */
public class SecurityHeadersFilter extends OncePerRequestFilter {

    private static final Pattern SCRIPT = Pattern.compile("<script>(.*?)</script>", Pattern.DOTALL);
    private static final Pattern STYLE = Pattern.compile("<style>(.*?)</style>", Pattern.DOTALL);

    private final String policy;

    /** @param page the HTML the app serves */
    public SecurityHeadersFilter(String page) {
        this.policy = "default-src 'none'; "
                + "script-src 'self'" + hashes(SCRIPT, page) + "; "
                + "style-src 'self'" + hashes(STYLE, page) + "; "
                + "connect-src 'self'; img-src 'self' data:; "
                + "base-uri 'none'; form-action 'self'; frame-ancestors 'none'";
    }

    String policy() {
        return policy;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("Content-Security-Policy", policy);
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");                       // for browsers that ignore frame-ancestors
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Permissions-Policy", "camera=(), microphone=(), geolocation=()");
        response.setHeader("Cross-Origin-Opener-Policy", "same-origin");
        if (request.getRequestURI().startsWith("/v1/")) {
            response.setHeader("Cache-Control", "no-store");                 // answers and admin data are never cached
        }
        // Only meaningful over HTTPS, and browsers ignore it otherwise. Behind the ingress TLS has already ended.
        if (request.isSecure() || "https".equalsIgnoreCase(request.getHeader("X-Forwarded-Proto"))) {
            response.setHeader("Strict-Transport-Security", "max-age=31536000");
        }
        chain.doFilter(request, response);
    }

    /** The CSP source for each inline block: the SHA-256 of exactly the text between the tags, as the browser computes it. */
    private static String hashes(Pattern tag, String page) {
        List<String> sources = new ArrayList<>();
        Matcher m = tag.matcher(page);
        while (m.find()) {
            try {
                String text = m.group(1).replace("\r\n", "\n");   // the HTML parser normalises line ends before the hash is taken
                byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
                sources.add(" 'sha256-" + Base64.getEncoder().encodeToString(hash) + "'");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);   // every Java runtime has SHA-256
            }
        }
        return String.join("", sources);
    }
}
