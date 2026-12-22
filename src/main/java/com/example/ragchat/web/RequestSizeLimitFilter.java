package com.example.ragchat.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Refuses a request body larger than {@code app.limits.max-request-bytes} with HTTP 413, before anything parses it.
 *
 * <p>Without this nothing bounded a body: a question is cut to 1,000 characters and a feedback comment to 500, but only AFTER the whole
 * JSON had been read into memory, so one caller could make the server hold many megabytes per request.
 *
 * <p>A request that declares its length is judged on the header (the container never hands over more bytes than declared). A request that
 * does not (chunked) is read here, at most one byte past the limit, and then replayed to the application, so both kinds get the same answer
 * and an endless body is cut off. It is a servlet filter, not an interceptor, so it covers every path, including ones added later.
 */
class RequestSizeLimitFilter extends OncePerRequestFilter {

    /** Says what happened and what to do; the chat page shows this text as it is. */
    static final String TOO_LARGE_BODY = "{\"error\":\"That message is too large. Please shorten it and try again.\"}";

    private final int maxBytes;

    RequestSizeLimitFilter(int maxBytes) {
        this.maxBytes = maxBytes;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        long declared = req.getContentLengthLong();
        if (declared > maxBytes) {
            refuse(res);
            return;
        }
        if (declared < 0) {                                   // no Content-Length: chunked, or no body at all
            byte[] body = req.getInputStream().readNBytes(maxBytes + 1);
            if (body.length > maxBytes) {
                refuse(res);
                return;
            }
            chain.doFilter(new ReadBodyRequest(req, body), res);
            return;
        }
        chain.doFilter(req, res);
    }

    private static void refuse(HttpServletResponse res) throws IOException {
        byte[] body = TOO_LARGE_BODY.getBytes(StandardCharsets.UTF_8);
        res.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
        res.setContentType("application/json");
        res.setContentLength(body.length);
        res.getOutputStream().write(body);
    }

    /** The request as it was, with its body served from the bytes already read. */
    private static final class ReadBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        ReadBodyRequest(HttpServletRequest req, byte[] body) {
            super(req);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return in.read();
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    return in.read(b, off, len);
                }

                @Override
                public boolean isFinished() {
                    return in.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException("the body has already been read");
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            Charset charset = getCharacterEncoding() == null ? StandardCharsets.UTF_8 : Charset.forName(getCharacterEncoding());
            return new BufferedReader(new InputStreamReader(new ByteArrayInputStream(body), charset));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
