package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.config.LimitsProperties;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServer;

/**
 * The size limit through a real Tomcat on a real socket, registered the way the application registers it. Mocks cannot show how the
 * container treats a chunked body or a declared length, and the client here sends both kinds.
 */
class RequestSizeLimitTomcatTest {

    private static final int MAX = 4096;
    private static final AtomicInteger reached = new AtomicInteger();
    private static WebServer server;
    private static URI uri;
    private static final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @BeforeAll
    static void start() {
        TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory(0);
        var limits = new Binder(new MapConfigurationPropertySource(java.util.Map.of("app.limits.max-request-bytes", String.valueOf(MAX))))
                .bindOrCreate("app.limits", LimitsProperties.class);
        var filter = new RequestSizeLimitConfig().requestSizeLimit(limits);
        server = factory.getWebServer(filter::onStartup, context -> context.addServlet("echo", new HttpServlet() {
            @Override
            protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
                reached.incrementAndGet();
                byte[] body = req.getInputStream().readAllBytes();
                res.getWriter().write("got " + body.length);
            }
        }).addMapping("/*"));
        server.start();
        uri = URI.create("http://127.0.0.1:" + server.getPort() + "/v1/chat/sync");
    }

    @AfterAll
    static void stop() {
        server.stop();
    }

    private static HttpResponse<String> send(HttpRequest.BodyPublisher body) throws Exception {
        return client.send(HttpRequest.newBuilder(uri).POST(body).timeout(java.time.Duration.ofSeconds(20)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static byte[] bytes(int n) {
        byte[] b = new byte[n];
        Arrays.fill(b, (byte) 'a');
        return b;
    }

    /** Declares its length. */
    private static HttpRequest.BodyPublisher sized(int n) {
        return HttpRequest.BodyPublishers.ofByteArray(bytes(n));
    }

    /** Does not declare a length, so the client sends it chunked. */
    private static HttpRequest.BodyPublisher chunked(int n) {
        return HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes(n)));
    }

    @Test
    void bodiesUpToTheLimitAreDeliveredWholeWithOrWithoutADeclaredLength() throws Exception {
        for (var body : new HttpRequest.BodyPublisher[] {sized(MAX), chunked(MAX), sized(10), chunked(10)}) {
            var r = send(body);
            assertThat(r.statusCode()).isEqualTo(200);
        }
        assertThat(send(sized(MAX)).body()).isEqualTo("got " + MAX);
        assertThat(send(chunked(MAX)).body()).isEqualTo("got " + MAX);
    }

    @Test
    void oneByteOverTheLimitIs413AndTheServletIsNeverReached() throws Exception {
        for (var body : new HttpRequest.BodyPublisher[] {sized(MAX + 1), chunked(MAX + 1), sized(200_000), chunked(200_000)}) {
            int before = reached.get();
            var r = send(body);
            assertThat(r.statusCode()).isEqualTo(413);
            assertThat(r.body()).isEqualTo(RequestSizeLimitFilter.TOO_LARGE_BODY);
            assertThat(r.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
            assertThat(reached).hasValue(before);
        }
    }

    @Test
    void theNextRequestOnTheSameClientStillWorks() throws Exception {
        assertThat(send(sized(200_000)).statusCode()).isEqualTo(413);
        assertThat(send(sized(5)).body()).isEqualTo("got 5");
    }
}
