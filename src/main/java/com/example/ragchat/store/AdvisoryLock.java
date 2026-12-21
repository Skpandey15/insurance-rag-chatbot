package com.example.ragchat.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A cluster-wide "only one at a time" lock kept in Postgres (an advisory lock). Used so that several replicas do not
 * index, or purge old data, at the same moment. Postgres releases the lock by itself when the holder's connection
 * dies, so a crashed pod cannot block the work forever.
 *
 * <p>The lock is held on its own connection for the whole run; the work itself uses ordinary pooled ones.
 */
public final class AdvisoryLock {

    private static final Logger log = LoggerFactory.getLogger(AdvisoryLock.class);

    private AdvisoryLock() {}

    /**
     * Runs {@code work} if nobody else holds the lock {@code key}; otherwise returns empty without running it.
     *
     * @param key  any constant, unique to one kind of work in this application
     * @param what a few words for the log, e.g. "indexing the documents"
     */
    public static <T> Optional<T> runExclusively(DataSource dataSource, long key, String what, Supplier<T> work) {
        try (Connection lockConnection = dataSource.getConnection()) {
            if (!tryLock(lockConnection, key)) {
                log.info("Another instance is {}; skipping this run", what);
                return Optional.empty();
            }
            try {
                return Optional.ofNullable(work.get());
            } finally {
                unlock(lockConnection, key);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not take the lock for " + what + ": " + e.getMessage(), e);
        }
    }

    private static boolean tryLock(Connection c, long key) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
            ps.setLong(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private static void unlock(Connection c, long key) {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_unlock(?)")) {
            ps.setLong(1, key);
            ps.execute();
        } catch (SQLException e) {
            log.warn("Could not release the lock (it is released when the connection closes): {}", e.getMessage());
        }
    }
}
