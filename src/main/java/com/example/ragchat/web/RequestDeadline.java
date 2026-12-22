package com.example.ragchat.web;

import com.example.ragchat.chat.CommitGate;
import com.example.ragchat.config.AppProperties;
import com.example.ragchat.config.TimeoutProperties;
import java.util.Map;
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
import org.slf4j.MDC;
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
 *
 * <p>Saving the turn is protected by a {@link CommitGate}: when time is up the deadline either cancels the request before it
 * starts saving (nothing is stored, the caller gets the 503) or finds it already saving and waits up to the commit grace
 * for it, so a stored turn is never answered with a 503. If the save itself is stuck past that grace (a database that does
 * not honour its own statement timeout), the deadline gives up and the turn may still be stored: that case is not covered.
 */
@Component
public class RequestDeadline implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(RequestDeadline.class);

    /**
     * How long a request that is already saving its turn may keep going after the deadline. The longest a statement can run
     * is the database's own statement_timeout (5 s); the save is a few statements, so 10 s covers a slow but healthy database.
     */
    static final long DEFAULT_COMMIT_GRACE_MILLIS = 10_000;

    private final long deadlineMillis;
    private final long commitGraceMillis;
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
        this(deadlineMillis, DEFAULT_COMMIT_GRACE_MILLIS);
    }

    /** For tests: also the commit grace in milliseconds. */
    public RequestDeadline(long deadlineMillis, long commitGraceMillis) {
        this.deadlineMillis = Math.max(0, deadlineMillis);
        this.commitGraceMillis = Math.max(0, commitGraceMillis);
    }

    /**
     * Runs {@code work} and returns its result, or throws {@link RequestDeadlineException} when it takes longer than the
     * deadline. An unchecked exception thrown by the work is rethrown as it is, so the normal error handling still applies.
     */
    public <T> T call(Supplier<T> work) {
        if (deadlineMillis <= 0) {
            return work.get();
        }
        CommitGate gate = new CommitGate();
        Supplier<T> logged = inCallersLogContext(work);
        Future<T> future = workers.submit(() -> gate.bindAround(logged));
        try {
            return future.get(deadlineMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            if (gate.tryCancel()) {
                future.cancel(true);
                throw new RequestDeadlineException(deadlineMillis);
            }
            return finishSaving(future);
        } catch (InterruptedException e) {
            gate.tryCancel();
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
     * The request was already saving its turn when time ran out: give it the grace period to finish, and hand the caller the
     * reply of the turn that was stored. Only if the save is stuck past the grace is the request given up on.
     */
    private <T> T finishSaving(Future<T> future) {
        try {
            return future.get(commitGraceMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            log.warn("A request was still saving its turn {} ms after its deadline; giving up on it", commitGraceMillis);
            future.cancel(true);
            throw new RequestDeadlineException(deadlineMillis);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new RequestDeadlineException(deadlineMillis);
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
        CommitGate gate = new CommitGate();
        Supplier<Object> logged = inCallersLogContext(() -> {
            body.run();
            return null;
        });
        Future<?> future = workers.submit(() -> gate.bindAround(logged));
        if (deadlineMillis <= 0) {
            return;
        }
        Supplier<Object> timedOut = inCallersLogContext(() -> {
            onTimeout.run();
            return null;
        });
        Thread.ofVirtual().name("deadline-", 0).start(() -> {
            try {
                future.get(deadlineMillis, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                if (gate.tryCancel()) {
                    if (future.cancel(true)) {   // false = it finished in the meantime: nothing to report
                        timedOut.get();
                    }
                    return;
                }
                // Already saving its turn: let it finish (it ends the stream itself); give up only if the save is stuck.
                try {
                    future.get(commitGraceMillis, TimeUnit.MILLISECONDS);
                } catch (TimeoutException late) {
                    if (future.cancel(true)) {
                        timedOut.get();
                    }
                } catch (InterruptedException | ExecutionException | CancellationException done) {
                    // finished or failed on its own
                }
            } catch (InterruptedException | ExecutionException | CancellationException e) {
                // finished or failed on its own; the body reports its own errors
            }
        });
    }

    /** Work handed to another thread logs under the same request id as the thread that asked for it. */
    private static <T> Supplier<T> inCallersLogContext(Supplier<T> work) {
        Map<String, String> context = MDC.getCopyOfContextMap();
        return () -> {
            if (context != null) {
                MDC.setContextMap(context);
            }
            try {
                return work.get();
            } finally {
                MDC.clear();   // the thread is one of ours and was made for this task
            }
        };
    }

    @Override
    public void destroy() {
        workers.shutdownNow();
    }
}
