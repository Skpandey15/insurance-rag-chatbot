package com.example.ragchat.auth;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** A stand-in identity provider on a loopback port: serves what the test sets and counts every request. Nothing leaves this machine. */
final class JwksIdpStub implements AutoCloseable {

    private final HttpServer server;
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicInteger redirectTargetRequests = new AtomicInteger();
    private volatile String body = "{\"keys\":[]}";
    private volatile int status = 200;
    private volatile long delayMillis = 0;
    private volatile boolean redirect = false;

    JwksIdpStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/jwks.json", exchange -> {
            requests.incrementAndGet();
            try {
                if (delayMillis > 0) {
                    Thread.sleep(delayMillis);
                }
                if (redirect) {
                    exchange.getResponseHeaders().add("Location", url("/elsewhere.json"));
                    exchange.sendResponseHeaders(302, -1);
                } else {
                    byte[] out = body.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(status, out.length == 0 ? -1 : out.length);
                    if (out.length > 0) {
                        exchange.getResponseBody().write(out);
                    }
                }
            } catch (InterruptedException | IOException ignored) {
                // the client gave up (a timeout test)
            } finally {
                exchange.close();
            }
        });
        server.createContext("/elsewhere.json", exchange -> {
            redirectTargetRequests.incrementAndGet();
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
    }

    String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    String jwksUrl() {
        return url("/jwks.json");
    }

    JwksIdpStub serve(String json) {
        this.body = json;
        this.status = 200;
        return this;
    }

    JwksIdpStub answer(int httpStatus, String json) {
        this.status = httpStatus;
        this.body = json;
        return this;
    }

    JwksIdpStub delay(long millis) {
        this.delayMillis = millis;
        return this;
    }

    JwksIdpStub redirectToElsewhere() {
        this.redirect = true;
        return this;
    }

    int requests() {
        return requests.get();
    }

    int redirectTargetRequests() {
        return redirectTargetRequests.get();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
