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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Offline path (design doc, section 3.2): load -> detect change -> chunk -> embed -> store.
 *
 * <ul>
 *   <li><b>Idempotent:</b> a document whose content hash is unchanged is skipped, so re-running is safe.
 *   <li><b>Checked:</b> an update of an index that already serves is all-or-nothing. The new text is written and the
 *       {@link IndexCheck} run inside ONE transaction, so customers keep seeing the previous documents until it passes,
 *       and keep them if it does not (or if any document cannot be read).
 *   <li><b>A first index has nothing to protect:</b> then each document is stored on its own, and one bad document is
 *       reported and skipped.
 * </ul>
 */
@Service
public class IngestionService {

    private static final Logger log = LoggerFactory.getLogger(IngestionService.class);

    /** {@code rejected}: why the whole update was refused (nothing was changed then); null otherwise. */
    public record IngestReport(
            int documentsSeen, int ingested, int unchanged, int archived, int chunksWritten, List<String> errors,
            String rejected) {

        public IngestReport(int documentsSeen, int ingested, int unchanged, int archived, int chunksWritten, List<String> errors) {
            this(documentsSeen, ingested, unchanged, archived, chunksWritten, errors, null);
        }
    }

    private record Prepared(ParsedDocument doc, List<Chunk> chunks, List<float[]> vectors) {}

    private final AppProperties props;
    private final DocumentLoader loader;
    private final Chunker chunker;
    private final Embedder embedder;
    private final ChunkRepository repo;
    private final IngestLock lock;
    private final IndexCheck check;
    private final PlatformTransactionManager transactions;
    private final IndexStatus status;
    private final boolean checkUpdates;

    public IngestionService(
            AppProperties props, DocumentLoader loader, Chunker chunker, Embedder embedder, ChunkRepository repo,
            IngestLock lock, IndexCheck check, PlatformTransactionManager transactions, IndexStatus status,
            @Value("${app.index-check:true}") boolean checkUpdates) {
        this.props = props;
        this.loader = loader;
        this.chunker = chunker;
        this.embedder = embedder;
        this.repo = repo;
        this.lock = lock;
        this.check = check;
        this.transactions = transactions;
        this.status = status;
        this.checkUpdates = checkUpdates;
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
        int unchanged = 0;
        Set<String> present = new HashSet<>();

        List<ParsedDocument> docs;
        try {
            docs = loader.loadAll(Path.of(props.docsDir()));
        } catch (Exception e) {
            log.error("Cannot load documents from {}", props.docsDir(), e);
            status.record("the documents could not be read: " + e.getMessage());
            return new IngestReport(0, 0, 0, 0, 0, List.of("load: " + e.getMessage()), status.rejection());
        }

        // Chunking and embedding happen first, outside any transaction: they are slow and touch nothing.
        List<Prepared> changed = new ArrayList<>();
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
                changed.add(new Prepared(doc, chunks, vectors));
            } catch (Exception e) {
                log.error("Failed to ingest {}", doc.docId(), e);
                errors.add(doc.docId() + ": " + e.getMessage());
            }
        }

        Set<String> serving = repo.activeDocIds();
        boolean removes = !present.isEmpty() && !present.containsAll(serving);
        boolean checked = checkUpdates && !serving.isEmpty() && (!changed.isEmpty() || removes);
        IngestReport report = checked
                ? applyChecked(docs.size(), unchanged, changed, present, errors)
                : apply(docs.size(), unchanged, changed, present, errors);
        status.record(report.rejected());
        log.info("Ingestion finished: {}", report);
        return report;
    }

    /** Each document on its own: one that fails is reported and the others still go in. */
    private IngestReport apply(int seen, int unchanged, List<Prepared> changed, Set<String> present, List<String> errors) {
        int ingested = 0;
        int chunksWritten = 0;
        for (Prepared p : changed) {
            try {
                store(p);
                ingested++;
                chunksWritten += p.chunks().size();
            } catch (Exception e) {
                log.error("Failed to ingest {}", p.doc().docId(), e);
                errors.add(p.doc().docId() + ": " + e.getMessage());
            }
        }
        return new IngestReport(seen, ingested, unchanged, archive(present), chunksWritten, errors);
    }

    /** Everything or nothing: written and checked in one transaction, committed only if the check passes. */
    private IngestReport applyChecked(int seen, int unchanged, List<Prepared> changed, Set<String> present, List<String> errors) {
        if (!errors.isEmpty()) {
            return rejected(seen, unchanged, errors, "a document could not be read: " + String.join("; ", errors));
        }
        try {
            return new TransactionTemplate(transactions).execute(transaction -> {
                changed.forEach(this::store);
                int archived = archive(present);
                IndexCheck.Verdict verdict = check.check();
                if (!verdict.passed()) {
                    transaction.setRollbackOnly();
                    return rejected(seen, unchanged, errors, verdict.summary());
                }
                log.info("Document update checked: {}", verdict.summary());
                int chunksWritten = changed.stream().mapToInt(p -> p.chunks().size()).sum();
                return new IngestReport(seen, changed.size(), unchanged, archived, chunksWritten, errors);
            });
        } catch (RuntimeException e) {
            log.error("The document update could not be applied or checked", e);
            return rejected(seen, unchanged, errors, "the update could not be applied or checked: " + e.getMessage());
        }
    }

    private static IngestReport rejected(int seen, int unchanged, List<String> errors, String reason) {
        log.error("Document update rejected, the previous documents stay in service: {}", reason);
        return new IngestReport(seen, 0, unchanged, 0, 0, errors, reason);
    }

    private void store(Prepared p) {
        repo.replaceDocument(p.doc(), p.chunks(), p.vectors());
        log.info("Ingested {} ({} chunks)", p.doc().docId(), p.chunks().size());
    }

    // Safety valve: never archive "everything missing" when the source folder looks empty (e.g. a bad mount).
    private int archive(Set<String> present) {
        return present.isEmpty() ? 0 : repo.archiveMissing(present);
    }
}
