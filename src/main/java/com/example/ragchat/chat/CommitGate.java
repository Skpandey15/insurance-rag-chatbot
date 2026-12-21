package com.example.ragchat.chat;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * One decision per request: does it get to save its turn, or has its deadline already won?
 *
 * <p>Without it a request could pass its "was I cancelled?" check, the deadline could then fire (the caller gets a 503), and
 * the worker would still save the turn: the retry would find the question already in the history. The two sides now meet at
 * one atomic switch:
 * <ul>
 *   <li>the worker calls {@link #beginCommit()} just before it saves. It either gets the switch (the request is now committed)
 *       or the deadline got there first and it throws {@link RequestCancelledException}, saving nothing;
 *   <li>the deadline calls {@link #tryCancel()} when time is up. It either gets the switch (the request will never save) or the
 *       worker is already saving, and the deadline must wait a short, bounded time for it instead of answering 503 for a turn
 *       that is being stored.
 * </ul>
 * Exactly one side wins, so "saved" and "answered 503" can no longer both happen. What it cannot cover: a save that is itself
 * stuck past the database's own limits; the deadline gives up on that one after its grace period (see RequestDeadline).
 *
 * <p>The gate reaches the worker through a thread-local that {@code RequestDeadline} sets around the work. Where there is no
 * deadline (tests, deadline switched off) there is no gate and {@link #beginCommit()} does nothing.
 */
public final class CommitGate {

    private enum State { RUNNING, COMMITTING, CANCELLED }

    private static final ThreadLocal<CommitGate> CURRENT = new ThreadLocal<>();

    private final AtomicReference<State> state = new AtomicReference<>(State.RUNNING);

    /** Runs {@code work} with this gate visible to {@link #beginCommit()} on the current thread. */
    public <T> T bindAround(Supplier<T> work) {
        CURRENT.set(this);
        try {
            return work.get();
        } finally {
            CURRENT.remove();
        }
    }

    /**
     * The worker's side: call right before saving anything the caller must not see twice.
     *
     * @throws RequestCancelledException when the deadline has already won; save nothing
     */
    public static void beginCommit() {
        CommitGate gate = CURRENT.get();
        if (gate == null) {
            return;
        }
        // Only the worker ever moves RUNNING -> COMMITTING, so finding COMMITTING after a failed swap means this request
        // already holds the switch (a second call is fine); finding CANCELLED means the deadline got there first.
        if (!gate.state.compareAndSet(State.RUNNING, State.COMMITTING) && gate.state.get() != State.COMMITTING) {
            throw new RequestCancelledException();
        }
    }

    /**
     * The deadline's side.
     *
     * @return true when the request is now cancelled and will never save; false when it is already saving (or has saved)
     */
    public boolean tryCancel() {
        return state.compareAndSet(State.RUNNING, State.CANCELLED);
    }
}
