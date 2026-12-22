package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServer;

/**
 * Through a real Tomcat, registered the way the application registers it: a streamed answer finishes with a second, async
 * dispatch of the same request, and only a real container shows that the filter runs on it.
 */
class RequestIdTomcatTest {

    @Test
    void bothDispatchesOfAnAsyncRequestLogUnderTheIdTheCallerIsGiven() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        var filter = new RequestIdConfig().requestId();
        WebServer server = new TomcatServletWebServerFactory(0).getWebServer(filter::onStartup, context -> {
            ServletRegistration.Dynamic servlet = context.addServlet("stream", new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
                    seen.add(req.getDispatcherType() + " " + MDC.get("requestId"));
                    if (req.getDispatcherType() == DispatcherType.REQUEST) {
                        AsyncContext async = req.startAsync();
                        async.start(async::dispatch);
                    } else {
                        res.getWriter().write("done");
                    }
                }
            });
            servlet.setAsyncSupported(true);
            servlet.addMapping("/*");
        });
        server.start();
        try {
            HttpResponse<String> res = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort() + "/v1/chat")).build(),
                    HttpResponse.BodyHandlers.ofString());
            String id = res.headers().firstValue("X-Request-Id").orElseThrow();
            assertThat(res.body()).isEqualTo("done");
            assertThat(seen).containsExactly("REQUEST " + id, "ASYNC " + id);
        } finally {
            server.stop();
        }
    }
}
