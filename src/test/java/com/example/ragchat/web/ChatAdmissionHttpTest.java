package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * The admission limit through a real Spring MVC configuration (the same {@link ChatAdmissionConfig} the application uses), with
 * a stand-in controller that stands for "the expensive part": every call to it is counted. What these tests pin down is what
 * the load test showed was missing: under pressure the answers are 200 or 429 and nothing else, the expensive part never runs
 * for a refused request, the page and probes stay open, and no slot leaks.
 */
class ChatAdmissionHttpTest {

    /** Stand-in for ChatController and the other endpoints. {@code work} controls how long an "answer" takes. */
    @RestController
    static class Probe {
        final AtomicInteger reached = new AtomicInteger();
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger maxActive = new AtomicInteger();
        volatile CountDownLatch hold = new CountDownLatch(0);
        volatile long workMillis = 0;
        volatile SseEmitter lastEmitter;

        private void enter() throws InterruptedException {
            reached.incrementAndGet();
            maxActive.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                hold.await(30, TimeUnit.SECONDS);
                if (workMillis > 0) {
                    Thread.sleep(workMillis);
                }
            } finally {
                active.decrementAndGet();
            }
        }

        @PostMapping(value = "/v1/chat/sync", produces = MediaType.APPLICATION_JSON_VALUE)
        String sync() throws InterruptedException {
            enter();
            return "{\"answer\":\"ok\"}";
        }

        @PostMapping(value = "/v1/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        SseEmitter stream() {
            reached.incrementAndGet();
            lastEmitter = new SseEmitter(30_000L);
            return lastEmitter;
        }

        @PostMapping("/v1/chat/boom")
        String boom() {
            throw new IllegalStateException("the handler failed");
        }

        @GetMapping("/healthz")
        String healthz() {
            return "ok";
        }

        @GetMapping("/readyz")
        String readyz() {
            return "ready";
        }

        @PostMapping("/v1/feedback")
        String feedback() {
            return "thanks";
        }

        @GetMapping("/v1/admin/stats")
        String stats() {
            return "stats";
        }
    }

    @Configuration
    @EnableWebMvc
    static class MvcOn {}

    private static final class Fixture {
        final ChatAdmission admission;
        final Probe probe = new Probe();
        final MockMvc mvc;

        Fixture(int limit, long waitMillis) {
            this.admission = new ChatAdmission(limit, waitMillis, 2, System::nanoTime, l -> {});
            GenericWebApplicationContext ctx = new GenericWebApplicationContext(new MockServletContext());
            new AnnotatedBeanDefinitionReader(ctx).register(MvcOn.class);
            ctx.registerBean(ChatAdmissionConfig.class, () -> new ChatAdmissionConfig(admission));   // the real registration
            ctx.registerBean(Probe.class, () -> probe);
            ctx.refresh();
            this.mvc = MockMvcBuilders.webAppContextSetup(ctx).build();
        }

        /** Starts a request on its own thread; it blocks inside the stand-in controller until {@code probe.hold} is released. */
        Thread startBlocked(List<Integer> statuses) {
            Thread t = new Thread(() -> {
                try {
                    statuses.add(mvc.perform(post("/v1/chat/sync")).andReturn().getResponse().getStatus());
                } catch (Exception e) {
                    statuses.add(-1);
                }
            });
            t.setDaemon(true);
            t.start();
            return t;
        }

        void awaitReached(int n) throws InterruptedException {
            long until = System.nanoTime() + 10_000_000_000L;
            while (probe.reached.get() < n) {
                assertThat(System.nanoTime()).as("the request reached the controller").isLessThan(until);
                Thread.sleep(2);
            }
        }
    }

    @Test
    void aSaturatedServiceRefusesWith429BeforeTheExpensivePartRunsAndRecoversWhenSlotsFree() throws Exception {
        Fixture f = new Fixture(2, 0);
        CountDownLatch release = new CountDownLatch(1);
        f.probe.hold = release;
        List<Integer> statuses = Collections.synchronizedList(new ArrayList<>());
        Thread a = f.startBlocked(statuses);
        Thread b = f.startBlocked(statuses);
        f.awaitReached(2);

        MockHttpServletResponse sync = f.mvc.perform(post("/v1/chat/sync")).andReturn().getResponse();
        MockHttpServletResponse stream = f.mvc.perform(post("/v1/chat").accept(MediaType.TEXT_EVENT_STREAM)).andReturn().getResponse();

        for (MockHttpServletResponse r : List.of(sync, stream)) {
            assertThat(r.getStatus()).isEqualTo(429);
            assertThat(r.getHeader("Retry-After")).isEqualTo("2");
            assertThat(r.getContentAsString()).contains("busy");
        }
        assertThat(f.probe.reached.get()).as("the refused requests never reached the controller: no retrieval, no embedding").isEqualTo(2);

        release.countDown();
        a.join(10_000);
        b.join(10_000);
        assertThat(statuses).containsExactlyInAnyOrder(200, 200);
        assertThat(f.admission.inFlight()).isZero();
        assertThat(f.mvc.perform(post("/v1/chat/sync")).andReturn().getResponse().getStatus()).as("a slot is free again").isEqualTo(200);
    }

    @Test
    void thePageTheProbesFeedbackAndTheAdminEndpointsStayOpenWhileTheChatIsSaturated() throws Exception {
        Fixture f = new Fixture(1, 0);
        f.probe.hold = new CountDownLatch(1);
        List<Integer> statuses = Collections.synchronizedList(new ArrayList<>());
        Thread a = f.startBlocked(statuses);
        f.awaitReached(1);
        assertThat(f.mvc.perform(post("/v1/chat/sync")).andReturn().getResponse().getStatus()).as("really saturated").isEqualTo(429);

        assertThat(f.mvc.perform(get("/healthz")).andReturn().getResponse().getStatus()).isEqualTo(200);
        assertThat(f.mvc.perform(get("/readyz")).andReturn().getResponse().getStatus()).isEqualTo(200);
        assertThat(f.mvc.perform(post("/v1/feedback")).andReturn().getResponse().getStatus()).isEqualTo(200);
        assertThat(f.mvc.perform(get("/v1/admin/stats")).andReturn().getResponse().getStatus()).isEqualTo(200);

        f.probe.hold.countDown();
        a.join(10_000);
    }

    @Test
    void underAStormEveryResponseIsAnAnswerOrA429TheLimitHoldsAndNoSlotLeaks() throws Exception {
        final int limit = 4;
        final int threads = 48;
        final int perThread = 25;
        Fixture f = new Fixture(limit, 20);
        f.probe.workMillis = 5;
        List<Integer> statuses = Collections.synchronizedList(new ArrayList<>());
        List<String> retryAfters = Collections.synchronizedList(new ArrayList<>());
        CyclicBarrier start = new CyclicBarrier(threads);
        List<Thread> all = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            Thread th = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        MockHttpServletResponse r = f.mvc.perform(post("/v1/chat/sync")).andReturn().getResponse();
                        statuses.add(r.getStatus());
                        if (r.getStatus() == 429) {
                            retryAfters.add(r.getHeader("Retry-After"));
                        }
                    }
                } catch (Exception e) {
                    statuses.add(-1);
                }
            });
            all.add(th);
            th.setDaemon(true);
            th.start();
        }
        for (Thread th : all) {
            th.join(120_000);
        }

        long answered = statuses.stream().filter(s -> s == 200).count();
        long refused = statuses.stream().filter(s -> s == 429).count();
        assertThat(statuses).hasSize(threads * perThread);
        assertThat(answered + refused).as("nothing but answers and 429s: no 500, no 503, no exception").isEqualTo(threads * perThread);
        assertThat(refused).as("48 callers against 4 slots must overflow").isGreaterThan(0);
        assertThat(answered).as("and the service keeps answering while it sheds").isGreaterThan(0);
        assertThat(retryAfters).as("every 429 says when to come back").hasSize((int) refused).containsOnly("2");
        assertThat(f.probe.maxActive.get()).as("never more than the limit inside the expensive part").isLessThanOrEqualTo(limit);
        assertThat(f.probe.reached.get()).as("only admitted requests reached it").isEqualTo((int) answered);
        assertThat(f.admission.inFlight()).as("no slot leaked").isZero();
        assertThat(f.admission.shedTotal()).isEqualTo(refused);
    }

    @Test
    void aStreamKeepsItsSlotUntilTheStreamEndsThenGivesItBack() throws Exception {
        Fixture f = new Fixture(1, 0);

        MvcResult open = f.mvc.perform(post("/v1/chat").accept(MediaType.TEXT_EVENT_STREAM)).andReturn();
        assertThat(open.getRequest().isAsyncStarted()).isTrue();
        assertThat(f.admission.inFlight()).as("the stream is in progress").isEqualTo(1);
        assertThat(f.mvc.perform(post("/v1/chat/sync")).andReturn().getResponse().getStatus())
                .as("so another question is refused").isEqualTo(429);

        f.probe.lastEmitter.send("hello");
        f.probe.lastEmitter.complete();
        MockHttpServletResponse finished = f.mvc.perform(asyncDispatch(open)).andReturn().getResponse();

        assertThat(finished.getStatus())
                .as("the dispatch of the finished stream must not be refused for lack of a slot (it already holds one)")
                .isEqualTo(200);
        assertThat(f.admission.inFlight()).as("released when the stream ended, once").isZero();
        assertThat(f.mvc.perform(post("/v1/chat/sync")).andReturn().getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void aHandlerThatThrowsStillGivesItsSlotBack() throws Exception {
        Fixture f = new Fixture(1, 0);

        assertThatThrownBy(() -> f.mvc.perform(post("/v1/chat/boom"))).hasRootCauseInstanceOf(IllegalStateException.class);

        assertThat(f.admission.inFlight()).as("a failing request must not use up the slot for ever").isZero();
        assertThat(f.mvc.perform(post("/v1/chat/sync")).andReturn().getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void aClientThatGoesAwayMidStreamGivesItsSlotBack() throws Exception {
        Fixture f = new Fixture(1, 0);
        MvcResult open = f.mvc.perform(post("/v1/chat").accept(MediaType.TEXT_EVENT_STREAM)).andReturn();
        assertThat(f.admission.inFlight()).isEqualTo(1);

        f.probe.lastEmitter.completeWithError(new IOException("client went away"));
        try {
            f.mvc.perform(asyncDispatch(open));
        } catch (Exception expected) {
            // the container reports the broken stream; what matters is below
        }

        assertThat(f.admission.inFlight()).as("a dropped stream must not hold a slot").isZero();
    }
}
