package com.example.ragchat.ingest;

import com.example.ragchat.store.AdvisoryLock;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * "Only one indexer at a time" across all replicas. With several replicas starting together, one indexes and the
 * others skip. See {@link AdvisoryLock}.
 */
@Component
public class IngestLock {

    private static final long LOCK_KEY = 7_301_001L;

    private final DataSource dataSource;

    public IngestLock(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** Runs {@code work} if no other instance is indexing; otherwise returns empty without running it. */
    public <T> Optional<T> runExclusively(Supplier<T> work) {
        return AdvisoryLock.runExclusively(dataSource, LOCK_KEY, "indexing the documents", work);
    }
}
