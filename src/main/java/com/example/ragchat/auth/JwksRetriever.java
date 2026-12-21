package com.example.ragchat.auth;

import com.nimbusds.jose.util.Resource;
import com.nimbusds.jose.util.ResourceRetriever;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Reads the identity provider's key set from the one URL the operator configured. It exists instead of the library's default
 * retriever for three reasons: redirects are NOT followed (a key set that "moved" is a configuration error, not something to
 * chase to a host nobody chose), the timeouts are explicit and short (a request waiting for a key waits at most the read
 * timeout), and the size is capped while reading, so a hostile or broken endpoint cannot make the service hold a large body.
 */
final class JwksRetriever implements ResourceRetriever {

    static final int MAX_BYTES = 64 * 1024;

    private final HttpClient client;
    private final Duration readTimeout;

    JwksRetriever() {
        this(Duration.ofSeconds(2), Duration.ofSeconds(3));
    }

    JwksRetriever(Duration connectTimeout, Duration readTimeout) {
        this.client = HttpClient.newBuilder().connectTimeout(connectTimeout).followRedirects(HttpClient.Redirect.NEVER).build();
        this.readTimeout = readTimeout;
    }

    @Override
    public Resource retrieveResource(URL url) throws IOException {
        try {
            HttpRequest request = HttpRequest.newBuilder(url.toURI()).timeout(readTimeout).header("Accept", "application/json").GET().build();
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (response.statusCode() != 200) {
                    throw new IOException("the key set endpoint answered HTTP " + response.statusCode());
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int n;
                while ((n = body.read(buffer)) != -1) {
                    out.write(buffer, 0, n);
                    if (out.size() > MAX_BYTES) {
                        throw new IOException("the key set is larger than " + MAX_BYTES + " bytes");
                    }
                }
                return new Resource(out.toString(StandardCharsets.UTF_8), response.headers().firstValue("Content-Type").orElse(null));
            }
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw new IOException("the key set URL is not valid", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while reading the key set", e);
        }
    }
}
