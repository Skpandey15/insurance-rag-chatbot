package com.example.ragchat.ingest;

import com.example.ragchat.config.AppProperties;
import com.example.ragchat.embed.Embedder;
import com.example.ragchat.store.ChunkRepository;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Offline path (design doc, section 3.2): load -> detect change -> chunk -> embed -> store.
 *
 * <ul>
 *   <li><b>Idempotent:</b> a document whose content hash is unchanged is skipped, so re-running is safe.
 *   <li><b>Failure-isolated:</b> one bad document is reported and skipped; it never aborts the whole run.
 * </ul>
 */
@Service
public class IngestionService {

    private static final Logger log = LoggerFactory.getLogger(IngestionService.class);

    public record IngestReport(
            int documentsSeen, int ingested, int unchanged, int archived, int chunksWritten, List<String> errors) {}

    private final AppProperties props;
    private final DocumentLoader loader;
    private final Chunker chunker;
    private final Embedder embedder;
    private final ChunkRepository repo;
    private final IngestLock lock;

    public IngestionService(
            AppProperties props, DocumentLoader loader, Chunker chunker, Embedder embedder, ChunkRepository repo,
            IngestLock lock) {
        this.props = props;
        this.loader = loader;
        this.chunker = chunker;
        this.embedder = embedder;
        this.repo = repo;
        this.lock = lock;
    }

    /**
     * Indexes the documents unless another instance is already doing it (then it does nothing and says so), so
     * several replicas can start at once.
     */
    public synchronized IngestReport ingest(boolean force) {
        return tryIngest(force)
                .orElseGet(() -> new IngestReport(0, 0, 0, 0, 0, List.of("skipped: another instance is indexing")));
    }

    /** Like {@link #ingest} but says plainly whether this call did the work: empty means another instance holds the lock. */
    public synchronized Optional<IngestReport> tryIngest(boolean force) {
        return lock.runExclusively(() -> doIngest(force));
    }

    private IngestReport doIngest(boolean force) {
        List<String> errors = new ArrayList<>();
        int ingested = 0;
        int unchanged = 0;
        int chunksWritten = 0;
        Set<String> present = new HashSet<>();

        List<ParsedDocument> docs;
        try {
            docs = loader.loadAll(Path.of(props.docsDir()));
        } catch (Exception e) {
            log.error("Cannot load documents from {}", props.docsDir(), e);
            return new IngestReport(0, 0, 0, 0, 0, List.of("load: " + e.getMessage()));
        }

        for (ParsedDocument doc : docs) {
            present.add(doc.docId());
            try {
                if (!force && repo.findHash(doc.docId()).filter(h -> h.equals(doc.contentHash())).isPresent()) {
                    unchanged++;
                    continue;
                }
                List<Chunk> chunks = chunker.chunk(doc.body(), doc.title());
                List<float[]> vectors = new ArrayList<>(chunks.size());
                for (Chunk c : chunks) {
                    vectors.add(embedder.embed(c.embeddingText()));
                }
                repo.replaceDocument(doc, chunks, vectors);
                ingested++;
                chunksWritten += chunks.size();
                log.info("Ingested {} ({} chunks)", doc.docId(), chunks.size());
            } catch (Exception e) {
                log.error("Failed to ingest {}", doc.docId(), e);
                errors.add(doc.docId() + ": " + e.getMessage());
            }
        }

        // Safety valve: never archive "everything missing" when the source folder looks empty (e.g. a bad mount).
        int archived = present.isEmpty() ? 0 : repo.archiveMissing(present);
        IngestReport report = new IngestReport(docs.size(), ingested, unchanged, archived, chunksWritten, errors);
        log.info("Ingestion finished: {}", report);
        return report;
    }
}
