package com.example.ragchat.web;

import com.example.ragchat.store.ChunkRepository;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Probes for orchestrators. Liveness = "the process answers". Readiness = "the database works AND there is
 * something indexed to answer from", so traffic is not sent to a pod that is still ingesting on startup.
 * They reveal nothing but a status word, so they are open.
 */
@RestController
public class HealthController {

    private final ChunkRepository chunks;

    public HealthController(ChunkRepository chunks) {
        this.chunks = chunks;
    }

    @GetMapping("/healthz")
    public Map<String, String> live() {
        return Map.of("status", "ok");
    }

    @GetMapping("/readyz")
    public ResponseEntity<Map<String, String>> ready() {
        try {
            Object active = chunks.stats().get("activeChunks");
            if (active instanceof Number n && n.longValue() > 0) {
                return ResponseEntity.ok(Map.of("status", "ready"));
            }
            return ResponseEntity.status(503).body(Map.of("status", "indexing"));
        } catch (RuntimeException e) {
            return ResponseEntity.status(503).body(Map.of("status", "database unavailable"));
        }
    }
}
