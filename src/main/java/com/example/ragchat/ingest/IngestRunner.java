package com.example.ragchat.ingest;

import com.example.ragchat.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Indexes new/changed documents when the app starts (unchanged ones are skipped by content hash), and tells
 * {@link IndexReadiness} when that is finished.
 *
 * <p>When another replica holds the indexing lock this one does not give up: it stays not-ready and tries again until it
 * has had its own turn. Its pass then finds everything unchanged and takes a moment, but it means "ready" is only reported
 * once the index is complete, not when the first document has been stored.
 */
@Component
public class IngestRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(IngestRunner.class);
    private static final long RETRY_MILLIS = 2_000;

    private final AppProperties props;
    private final IngestionService ingestion;
    private final IndexReadiness readiness;
    private final long retryMillis;

    @Autowired
    public IngestRunner(AppProperties props, IngestionService ingestion, IndexReadiness readiness) {
        this(props, ingestion, readiness, RETRY_MILLIS);
    }

    IngestRunner(AppProperties props, IngestionService ingestion, IndexReadiness readiness, long retryMillis) {
        this.props = props;
        this.ingestion = ingestion;
        this.readiness = readiness;
        this.retryMillis = retryMillis;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!props.ingestOnStartup()) {
            readiness.markDone();   // indexing is somebody else's job (an operator); readiness is then just "something is indexed"
            return;
        }
        int waits = 0;
        while (ingestion.tryIngest(false).isEmpty()) {
            if (waits++ % 30 == 0) {
                log.info("Another instance is indexing the documents; staying not ready until it is finished");
            }
            try {
                Thread.sleep(retryMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;   // shutting down: do not report ready
            }
        }
        readiness.markDone();
    }
}
