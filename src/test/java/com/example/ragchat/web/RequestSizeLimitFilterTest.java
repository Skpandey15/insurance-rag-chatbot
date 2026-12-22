package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.ragchat.config.LimitsProperties;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** The size limit on its own: which requests get through, what the rest are told, and that nothing is read past the limit. */
class RequestSizeLimitFilterTest {

    private static final int MAX = 100;

    private static byte[] bytes(int n) {
        byte[] b = new byte[n];
        Arrays.fill(b, (byte) 'a');
        return b;
    }

    /** A request with a Content-Length header equal to its body. */
    private static MockHttpServletRequest declared(int size) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/v1/chat/sync");
        r.setContent(bytes(size));
        return r;
    }

    /** A chunked request: no length is declared, the body is whatever the stream yields (possibly endless: size -1). */
    private static MockHttpServletRequest chunked(int size, AtomicLong read) {
        return new MockHttpServletRequest("POST", "/v1/chat/sync") {
            private long sent;

            @Override
            public long getContentLengthLong() {
                return -1;
            }

            @Override
            public int getContentLength() {
                return -1;
            }

            @Override
            public ServletInputStream getInputStream() {
                return new ServletInputStream() {
                    @Override
                    public int read() {
                        if (size >= 0 && sent >= size) {
                            return -1;
                        }
                        sent++;
                        read.incrementAndGet();
                        return 'a';
                    }

                    @Override
                    public boolean isFinished() {
                        return size >= 0 && sent >= size;
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setReadListener(ReadListener listener) {}
                };
            }
        };
    }

    private record Outcome(int status, String body, String seenByApp) {}

    private static Outcome run(HttpServletRequest req) throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicReference<String> seen = new AtomicReference<>();
        new RequestSizeLimitFilter(MAX).doFilter(req, res, new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest request, jakarta.servlet.ServletResponse response) throws java.io.IOException {
                seen.set(new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            }
        });
        return new Outcome(res.getStatus(), res.getContentAsString(), seen.get());
    }

    @Test
    void aDeclaredBodyUpToTheLimitReachesTheApplication() throws Exception {
        for (int size : new int[] {0, 1, MAX - 1, MAX}) {
            Outcome o = run(declared(size));
            assertThat(o.status()).as("size %d", size).isEqualTo(200);
            assertThat(o.seenByApp()).hasSize(size);
        }
    }

    @Test
    void aDeclaredBodyOverTheLimitIsAnswered413AndNeverReachesTheApplication() throws Exception {
        for (int size : new int[] {MAX + 1, MAX * 1000}) {
            Outcome o = run(declared(size));
            assertThat(o.status()).as("size %d", size).isEqualTo(413);
            assertThat(o.seenByApp()).isNull();
            assertThat(o.body()).isEqualTo(RequestSizeLimitFilter.TOO_LARGE_BODY).contains("too large");
        }
    }

    @Test
    void aHugeDeclaredLengthIsRefusedWithoutReadingAnything() throws Exception {
        AtomicLong read = new AtomicLong();
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/v1/feedback") {
            @Override
            public long getContentLengthLong() {
                return 5_000_000_000L;                       // larger than an int can hold
            }

            @Override
            public ServletInputStream getInputStream() {
                throw new AssertionError("the body must not be read");
            }
        };
        assertThat(run(r).status()).isEqualTo(413);
        assertThat(read).hasValue(0);
    }

    @Test
    void aChunkedBodyUpToTheLimitIsReplayedToTheApplicationUnchanged() throws Exception {
        for (int size : new int[] {0, 1, MAX - 1, MAX}) {
            Outcome o = run(chunked(size, new AtomicLong()));
            assertThat(o.status()).as("size %d", size).isEqualTo(200);
            assertThat(o.seenByApp()).isEqualTo("a".repeat(size));
        }
    }

    @Test
    void aChunkedBodyOverTheLimitIsRefused() throws Exception {
        Outcome o = run(chunked(MAX + 1, new AtomicLong()));
        assertThat(o.status()).isEqualTo(413);
        assertThat(o.seenByApp()).isNull();
    }

    @Test
    void anEndlessChunkedBodyIsReadOneByteOverTheLimitAndNoFurther() throws Exception {
        AtomicLong read = new AtomicLong();
        assertThat(run(chunked(-1, read)).status()).isEqualTo(413);
        assertThat(read).hasValue(MAX + 1);
    }

    @Test
    void theReplayedRequestDeclaresItsRealLengthAndCanBeReadAsText() throws Exception {
        MockHttpServletRequest r = chunked(7, new AtomicLong());
        AtomicReference<String> text = new AtomicReference<>();
        AtomicLong length = new AtomicLong();
        AtomicReference<Boolean> finished = new AtomicReference<>();
        new RequestSizeLimitFilter(MAX).doFilter(r, new MockHttpServletResponse(), (req, res) -> {
            length.set(req.getContentLengthLong() + req.getContentLength());
            text.set(req.getReader().readLine());
            ServletInputStream in = req.getInputStream();
            in.readAllBytes();
            finished.set(in.isFinished() && in.isReady());
        });
        assertThat(length).hasValue(14);
        assertThat(text).hasValue("aaaaaaa");
        assertThat(finished).hasValue(true);
    }

    // ------------------------------------------------------------------ settings

    private static LimitsProperties bind(String maxBytes) {
        var values = maxBytes == null ? java.util.Map.<String, String>of() : java.util.Map.of("app.limits.max-request-bytes", maxBytes);
        return new Binder(new MapConfigurationPropertySource(values)).bindOrCreate("app.limits", LimitsProperties.class);
    }

    @Test
    void theDefaultIs64KiBAndTheFilterIsOnAndAheadOfTheApplication() {
        assertThat(bind(null).maxRequestBytes()).isEqualTo(65_536);
        var bean = new RequestSizeLimitConfig().requestSizeLimit(bind(null));
        assertThat(bean.isEnabled()).isTrue();
        assertThat(bean.getUrlPatterns()).containsExactly("/*");
        assertThat(bean.getOrder()).isEqualTo(RequestSizeLimitConfig.ORDER);
        assertThat(bean.isAsyncSupported()).as("streaming chat needs async support through every filter").isTrue();
    }

    @Test
    void theShippedConfigurationHasTheLimitOn() {
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withInitializer(new org.springframework.boot.test.context.ConfigDataApplicationContextInitializer())   // the real application.yml
                .run(context -> assertThat(Binder.get(context.getEnvironment()).bindOrCreate("app.limits", LimitsProperties.class).maxRequestBytes())
                        .isEqualTo(65_536));
    }

    @Test
    void theFilterRunsAfterTheRequestMetricsFilterSoRefusalsAreCounted() {
        int metricsFilter = org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 1;
        assertThat(new RequestSizeLimitConfig().requestSizeLimit(bind(null)).getOrder()).isGreaterThan(metricsFilter).isLessThan(0);
    }

    @Test
    void zeroSwitchesItOffAndANegativeNumberFailsTheStart() {
        assertThat(new RequestSizeLimitConfig().requestSizeLimit(bind("0")).isEnabled()).isFalse();
        assertThatThrownBy(() -> bind("-1")).hasStackTraceContaining("max-request-bytes is -1");
    }
}
