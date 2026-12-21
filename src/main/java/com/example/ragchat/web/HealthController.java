package com.example.ragchat.web;

import com.example.ragchat.ingest.IndexReadiness;
import com.example.ragchat.store.ChunkRepository;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Probes for orchestrators. Liveness = "the process answers". Readiness = "the database works AND there is
 * something indexed to answer from AND this instance has finished its startup indexing pass", so traffic is not sent to a
 * pod that is still ingesting on startup.
 * They reveal nothing but a status word, so they are open.
 */
@RestController
public class HealthController {

    private final ChunkRepository chunks;
    private final IndexReadiness indexing;

    public HealthController(ChunkRepository chunks, IndexReadiness indexing) {
        this.chunks = chunks;
        this.indexing = indexing;
    }

    @GetMapping("/healthz")
    public Map<String, String> live() {
        return Map.of("status", "ok");
    }

    @GetMapping("/readyz")
    public ResponseEntity<Map<String, String>> ready() {
        try {
            Object active = chunks.stats().get("activeChunks");
            // "Something is indexed" is not enough: the documents are stored one at a time, so the first one makes the count
            // positive while the rest are still missing. Ready means this instance's own startup pass has finished.
            if (indexing.isDone() && active instanceof Number n && n.longValue() > 0) {
                return ResponseEntity.ok(Map.of("status", "ready"));
            }
            return ResponseEntity.status(503).body(Map.of("status", "indexing"));
        } catch (RuntimeException e) {
            return ResponseEntity.status(503).body(Map.of("status", "database unavailable"));
        }
    }
}
