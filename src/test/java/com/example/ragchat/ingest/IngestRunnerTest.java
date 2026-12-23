package com.example.ragchat.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.ragchat.config.AppProperties;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/** When an instance may say it is ready: only after its own startup indexing pass, never after merely the first document. */
class IngestRunnerTest {

    private static AppProperties props(boolean ingestOnStartup) {
        return new AppProperties(null, null, null, null, ingestOnStartup, null, null, null, null, null, null);
    }

    private static final IngestionService.IngestReport DONE = new IngestionService.IngestReport(9, 9, 0, 0, 40, List.of());

    /** An IngestionService whose answers are scripted: each call takes the next step. */
    private static final class Scripted extends IngestionService {
        final Deque<Supplier<Optional<IngestionService.IngestReport>>> steps = new ArrayDeque<>();
        final List<String> calls = new ArrayList<>();

        Scripted() {
            super(null, null, null, null, null, null, null, null, null, true);
        }

        @Override
        public synchronized Optional<IngestionService.IngestReport> tryIngest(boolean force) {
            calls.add("tryIngest(" + force + ")");
            return steps.removeFirst().get();
        }
    }

    @Test
    void notReadyWhileTheFirstPassIsStillRunningAndReadyOnceItIsOver() throws Exception {
        IndexReadiness readiness = new IndexReadiness();
        Scripted ingestion = new Scripted();
        List<Boolean> readyDuringThePass = new ArrayList<>();
        ingestion.steps.add(() -> {
            readyDuringThePass.add(readiness.isDone());   // documents are being stored right now
            return Optional.of(DONE);
        });

        assertThat(readiness.isDone()).isFalse();
        new IngestRunner(props(true), ingestion, readiness, 1).run(null);

        assertThat(readyDuringThePass).containsExactly(false);
        assertThat(readiness.isDone()).isTrue();
    }

    @Test
    void anInstanceThatFindsAnotherIndexingWaitsAndStaysNotReadyUntilItHasHadItsOwnPass() {
        IndexReadiness readiness = new IndexReadiness();
        Scripted ingestion = new Scripted();
        List<Boolean> readyAtEachTry = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            ingestion.steps.add(() -> {
                readyAtEachTry.add(readiness.isDone());
                return Optional.empty();                  // the lock is held by another replica
            });
        }
        ingestion.steps.add(() -> {
            readyAtEachTry.add(readiness.isDone());
            return Optional.of(DONE);                     // its turn: everything is unchanged, so this is quick
        });

        new IngestRunner(props(true), ingestion, readiness, 1).run(null);

        assertThat(ingestion.calls).hasSize(4).containsOnly("tryIngest(false)");
        assertThat(readyAtEachTry).containsExactly(false, false, false, false);
        assertThat(readiness.isDone()).isTrue();
    }

    @Test
    void withStartupIndexingSwitchedOffTheInstanceIsReadyAtOnceAndNeverIndexes() {
        IndexReadiness readiness = new IndexReadiness();
        Scripted ingestion = new Scripted();

        new IngestRunner(props(false), ingestion, readiness, 1).run(null);

        assertThat(readiness.isDone()).isTrue();
        assertThat(ingestion.calls).isEmpty();
    }

    @Test
    void aFailedPassNeverReportsReadyAndTheStartupFailsAsItAlwaysDid() {
        IndexReadiness readiness = new IndexReadiness();
        Scripted ingestion = new Scripted();
        ingestion.steps.add(() -> {
            throw new IllegalStateException("Could not take the lock for indexing the documents: database down");
        });

        assertThatThrownBy(() -> new IngestRunner(props(true), ingestion, readiness, 1).run(null))
                .isInstanceOf(IllegalStateException.class);
        assertThat(readiness.isDone()).isFalse();
    }

    @Test
    void anInterruptedWaitDoesNotReportReadyAndKeepsTheInterruptFlag() {
        IndexReadiness readiness = new IndexReadiness();
        Scripted ingestion = new Scripted();
        ingestion.steps.add(Optional::empty);
        Thread.currentThread().interrupt();               // the sleep after the first miss throws at once

        try {
            new IngestRunner(props(true), ingestion, readiness, 60_000).run(null);

            assertThat(readiness.isDone()).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();                         // clear it so other tests on this thread are not affected
        }
    }
}
