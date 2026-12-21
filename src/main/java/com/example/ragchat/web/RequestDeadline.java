package com.example.ragchat.web;

import com.example.ragchat.config.AppProperties;
import com.example.ragchat.config.TimeoutProperties;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Gives a request a deadline. The work runs on its own virtual thread and the caller waits for it at most
 * {@code app.timeouts.request-deadline-seconds}. When the time is up the caller gets an answer at once (a
 * {@link RequestDeadlineException}, HTTP 503) and the worker is interrupted, which closes the socket it is blocked on, so a
 * stalled database call or a hung HTTP call does not keep a thread and a pool connection for ever.
 *
 * <p>Interrupting cannot stop work that is only computing (the embedding model, for example). That work finishes in the
 * background and its result is dropped; {@code ChatService} checks for the interrupt between its steps so it does not go on
 * to save a turn nobody will read.
 *
 * <p>The worker runs on a different thread than the request handler, so anything kept in a thread-local is not visible to
 * it. Pass what the work needs as arguments.
 */
@Component
public class RequestDeadline implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(RequestDeadline.class);

    private final long deadlineMillis;
    private final ExecutorService workers =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("chat-", 0).factory());

    @Autowired
    public RequestDeadline(TimeoutProperties props, AppProperties app) {
        this(props.requestDeadlineSeconds() * 1000L);
        long llmMillis = app.llm() == null ? 0 : app.llm().timeoutSeconds() * 1000L;
        if (deadlineMillis > 0 && deadlineMillis <= llmMillis) {
            log.warn("app.timeouts.request-deadline-seconds ({}) is not longer than app.llm.timeout-seconds ({}): "
                    + "every Claude answer that takes its full time will be cut off", props.requestDeadlineSeconds(),
                    app.llm().timeoutSeconds());
        }
    }

    /** For tests: the deadline in milliseconds; 0 or less = no deadline. */
    public RequestDeadline(long deadlineMillis) {
        this.deadlineMillis = Math.max(0, deadlineMillis);
    }

    /**
     * Runs {@code work} and returns its result, or throws {@link RequestDeadlineException} when it takes longer than the
     * deadline. An unchecked exception thrown by the work is rethrown as it is, so the normal error handling still applies.
     */
    public <T> T call(Supplier<T> work) {
        if (deadlineMillis <= 0) {
            return work.get();
        }
        Future<T> future = workers.submit(work::get);
        try {
            return future.get(deadlineMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new RequestDeadlineException(deadlineMillis);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new RequestDeadlineException(deadlineMillis);   // the handler thread itself was interrupted (shutting down)
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException r) {
                throw r;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new IllegalStateException(cause);
        }
    }

    /**
     * Starts {@code body} and returns at once (for the streaming endpoint, where the response outlives this call). If the
     * body is still running when the deadline passes it is interrupted and {@code onTimeout} runs, once; if the body
     * finished first, {@code onTimeout} never runs.
     */
    public void runAsync(Runnable body, Runnable onTimeout) {
        Future<?> future = workers.submit(body);
        if (deadlineMillis <= 0) {
            return;
        }
        Thread.ofVirtual().name("deadline-", 0).start(() -> {
            try {
                future.get(deadlineMillis, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                if (future.cancel(true)) {   // false = it finished in the meantime: nothing to report
                    onTimeout.run();
                }
            } catch (InterruptedException | ExecutionException | CancellationException e) {
                // finished or failed on its own; the body reports its own errors
            }
        });
    }

    @Override
    public void destroy() {
        workers.shutdownNow();
    }
}
