package com.example.ragchat.ingest;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * A cluster-wide "only one indexer at a time" lock, kept in Postgres as an advisory lock. With several replicas
 * starting together, one indexes and the others skip; the database also releases the lock by itself if the holder
 * dies, so a crashed pod cannot block indexing forever.
 *
 * <p>The lock is held on its own connection for the whole run; the indexing itself uses ordinary pooled ones.
 */
@Component
public class IngestLock {

    private static final Logger log = LoggerFactory.getLogger(IngestLock.class);
    private static final long LOCK_KEY = 7_301_001L; // any constant, unique to this application

    private final DataSource dataSource;

    public IngestLock(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** Runs {@code work} if no other instance is indexing; otherwise returns empty without running it. */
    public <T> Optional<T> runExclusively(Supplier<T> work) {
        try (Connection lockConnection = dataSource.getConnection()) {
            if (!tryLock(lockConnection)) {
                log.info("Another instance is indexing the documents; skipping this run");
                return Optional.empty();
            }
            try {
                return Optional.ofNullable(work.get());
            } finally {
                unlock(lockConnection);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not take the indexing lock: " + e.getMessage(), e);
        }
    }

    private static boolean tryLock(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
            ps.setLong(1, LOCK_KEY);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private static void unlock(Connection c) {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_unlock(?)")) {
            ps.setLong(1, LOCK_KEY);
            ps.execute();
        } catch (SQLException e) {
            log.warn("Could not release the indexing lock (it is released when the connection closes): {}", e.getMessage());
        }
    }
}
