package com.example.ragchat.store;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Every pooled connection starts with a short {@code statement_timeout} (a few seconds, see application.yml) so a stalled
 * query on the customer path fails fast. Batch work (re-indexing a document, the retention purge, erasing a customer's data)
 * legitimately takes longer, so it raises the limit for ITS OWN transaction only: {@code SET LOCAL} reverts at commit or
 * rollback, so the connection goes back to the pool with the short limit intact.
 */
final class MaintenanceTimeouts {

    /** Long enough for a batch step on a busy database, short enough that a stuck one still ends. */
    static final long STATEMENT_MILLIS = 120_000;

    private MaintenanceTimeouts() {}

    /**
     * Must run inside a transaction: outside one, Postgres only warns and the setting does nothing, which would leave the
     * batch work on the short limit without anyone noticing. So this fails loudly instead.
     */
    static void relax(JdbcTemplate jdbc) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("MaintenanceTimeouts.relax must run inside a transaction (SET LOCAL has no effect outside one)");
        }
        jdbc.execute("SET LOCAL statement_timeout = " + STATEMENT_MILLIS);
    }
}
