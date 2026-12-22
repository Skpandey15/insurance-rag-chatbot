package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.example.ragchat.config.AuthProperties;
import com.example.ragchat.config.LimitsProperties;
import jakarta.servlet.DispatcherType;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * A streamed answer passes through the servlet container twice: once when the request arrives, and again (an ASYNC dispatch) when the
 * stream has finished, and Spring runs the interceptors both times. Through the real {@link CustomerAccess} registration, these pin that
 * the caller is counted once per question and that nothing is written into a finished stream.
 */
class StreamingRequestChecksTest {

    @RestController
    static class Probe {
        volatile SseEmitter lastEmitter;

        @PostMapping(value = "/v1/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        SseEmitter stream() {
            lastEmitter = new SseEmitter(30_000L);
            return lastEmitter;
        }
    }

    @Configuration
    @EnableWebMvc
    static class MvcOn {}

    private final Probe probe = new Probe();

    /**
     * One request a minute after the burst, so nothing refills during the test; loopback NOT exempt (MockMvc calls from 127.0.0.1).
     * Bound by name rather than through the constructor, so a new setting does not break this test.
     */
    private static LimitsProperties limits(int burst) {
        return new Binder(new MapConfigurationPropertySource(Map.of("app.limits.requests-per-minute", "1", "app.limits.burst",
                String.valueOf(burst), "app.limits.exempt-loopback", "false"))).bindOrCreate("app.limits", LimitsProperties.class);
    }

    private MockMvc mvc(int burst) {
        var access = new CustomerAccess(
                new AuthProperties("off", new AuthProperties.Jwt("HS256", "", "", "", "", 30, 4096)),
                limits(burst));
        GenericWebApplicationContext ctx = new GenericWebApplicationContext(new MockServletContext());
        new AnnotatedBeanDefinitionReader(ctx).register(MvcOn.class);
        ctx.registerBean(CustomerAccess.class, () -> access);
        ctx.registerBean(Probe.class, () -> probe);
        ctx.refresh();
        return MockMvcBuilders.webAppContextSetup(ctx).build();
    }

    /** One whole streamed question: arrive, send a token, finish, and go back through the container. Returns what the client received. */
    private MockHttpServletResponse ask(MockMvc mvc) throws Exception {
        MvcResult open = mvc.perform(post("/v1/chat").accept(MediaType.TEXT_EVENT_STREAM)).andReturn();
        if (!open.getRequest().isAsyncStarted()) {
            return open.getResponse();                    // refused at the door
        }
        probe.lastEmitter.send(SseEmitter.event().name("token").data("hello"));
        probe.lastEmitter.complete();
        return mvc.perform(asyncDispatch(open)).andReturn().getResponse();
    }

    @Test
    void aStreamedQuestionIsChargedOnceSoTheBurstAllowsThatManyQuestions() throws Exception {
        MockMvc mvc = mvc(3);
        for (int i = 1; i <= 3; i++) {
            MockHttpServletResponse r = ask(mvc);
            assertThat(r.getStatus()).as("question %d of the burst", i).isEqualTo(200);
            assertThat(r.getContentAsString()).as("question %d", i).contains("hello").doesNotContain("Too many requests");
        }
        assertThat(ask(mvc).getStatus()).as("the one after the burst").isEqualTo(429);
    }

    @Test
    void onlyTheAsyncReDispatchIsFreeEveryOtherKindOfDispatchIsStillCounted() throws Exception {
        for (DispatcherType type : new DispatcherType[] {DispatcherType.REQUEST, DispatcherType.FORWARD, DispatcherType.ERROR, DispatcherType.INCLUDE}) {
            RateLimitInterceptor interceptor = new RateLimitInterceptor(limits(1));
            assertThat(call(interceptor, type)).as("%s: first", type).isTrue();
            assertThat(call(interceptor, type)).as("%s: second", type).isFalse();
        }
        RateLimitInterceptor interceptor = new RateLimitInterceptor(limits(1));
        for (int i = 0; i < 5; i++) {
            assertThat(call(interceptor, DispatcherType.ASYNC)).isTrue();
        }
        assertThat(call(interceptor, DispatcherType.REQUEST)).as("the async passes used up nothing").isTrue();
    }

    private static boolean call(RateLimitInterceptor interceptor, DispatcherType type) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/v1/chat");
        req.setRemoteAddr("10.0.0.5");
        req.setDispatcherType(type);
        return interceptor.preHandle(req, new MockHttpServletResponse(), null);
    }

    @Test
    void nothingIsWrittenIntoTheFinishedStreamWhenTheAllowanceRanOut() throws Exception {
        MockHttpServletResponse r = ask(mvc(1));
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(r.getContentAsString()).contains("hello").doesNotContain("Too many requests").doesNotContain("error");
    }
}
