package com.example.ragchat.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.ingest.IndexReadiness;
import com.example.ragchat.ingest.IngestRunner;
import com.example.ragchat.store.ChunkRepository;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HealthControllerTest {

    private static final class FakeChunks extends ChunkRepository {
        long chunks;
        boolean databaseDown;

        FakeChunks(long chunks) {
            super(null);
            this.chunks = chunks;
        }

        @Override
        public Map<String, Object> stats() {
            if (databaseDown) {
                throw new org.springframework.dao.DataAccessResourceFailureException("connection refused");
            }
            return Map.of("activeDocuments", chunks > 0 ? 1L : 0L, "activeChunks", chunks);
        }
    }

    private static IndexReadiness done() {
        IndexReadiness r = new IndexReadiness();
        try {   // the same entry point the runner uses; with startup indexing off it marks the instance done
            new IngestRunner(new com.example.ragchat.config.AppProperties(null, null, null, null, false, null, null, null, null, null, null), null, r)
                    .run(null);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        return r;
    }

    @Test
    void notReadyWhileTheFirstDocumentIsStoredButTheRestAreStillBeingIndexed() {
        // This is the defect found on 2026-12-20: chunks > 0 after the first document, so the old check said "ready".
        var health = new HealthController(new FakeChunks(7), new IndexReadiness());

        var res = health.ready();

        assertThat(res.getStatusCode().value()).isEqualTo(503);
        assertThat(res.getBody()).containsEntry("status", "indexing");
    }

    @Test
    void readyOnlyWhenStartupIndexingIsDoneAndSomethingIsIndexed() {
        assertThat(new HealthController(new FakeChunks(7), done()).ready().getStatusCode().value()).isEqualTo(200);
        var empty = new HealthController(new FakeChunks(0), done()).ready();
        assertThat(empty.getStatusCode().value()).isEqualTo(503);
        assertThat(empty.getBody()).containsEntry("status", "indexing");
    }

    @Test
    void aDatabaseOutageIsReportedAsSuchWhateverTheIndexingState() {
        FakeChunks down = new FakeChunks(7);
        down.databaseDown = true;
        for (IndexReadiness r : new IndexReadiness[] {new IndexReadiness(), done()}) {
            var res = new HealthController(down, r).ready();
            assertThat(res.getStatusCode().value()).isEqualTo(503);
            assertThat(res.getBody()).containsEntry("status", "database unavailable");
        }
    }

    @Test
    void livenessDoesNotDependOnIndexing() {
        assertThat(new HealthController(new FakeChunks(0), new IndexReadiness()).live()).containsEntry("status", "ok");
    }
}
