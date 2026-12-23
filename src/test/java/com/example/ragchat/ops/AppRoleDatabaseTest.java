package com.example.ragchat.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.ragchat.testdb.RealDatabase;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** What the service's own database user may and may not do, asked of a real database. */
class AppRoleDatabaseTest {

    // A name of its own: roles belong to the whole server, and this must never touch the one a running service logs in with.
    private static final String ROLE = "ragtest_app_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);

    static RealDatabase db;

    @BeforeAll
    static void start() {
        db = RealDatabase.create();
        AppRole.grant(db.dataSource(), ROLE, "first-password");
        AppRole.grant(db.dataSource(), ROLE, "test-password");   // every release runs it again
    }

    @AfterAll
    static void stop() {
        if (db != null) {
            db.jdbc().execute("DROP OWNED BY " + ROLE);
            db.jdbc().execute("DROP ROLE " + ROLE);
            db.close();
        }
    }

    @Test
    void itReadsAndWritesRowsAndNothingMore() {
        try (var pool = db.pool(ROLE, "test-password")) {
            JdbcTemplate app = new JdbcTemplate(pool);

            app.update("INSERT INTO token_usage (day, tokens) VALUES ('2026-01-01', 5)");
            app.update("UPDATE token_usage SET tokens = 6");
            assertThat(app.queryForObject("SELECT tokens FROM token_usage", Long.class)).isEqualTo(6);
            app.update("DELETE FROM token_usage");

            // The record of operator actions: the service adds to it and reads it, and cannot rewrite it.
            app.update("INSERT INTO admin_audit (actor, action, status) VALUES ('a', 'PUT /v1/admin/mode', 200)");
            assertThat(app.queryForObject("SELECT count(*) FROM admin_audit", Integer.class)).isEqualTo(1);

            for (String forbidden : new String[] {
                    "UPDATE admin_audit SET actor = 'someone else'", "DELETE FROM admin_audit",
                    "CREATE TABLE other (x int)", "ALTER TABLE messages ADD COLUMN x int", "DROP TABLE messages", "TRUNCATE messages",
                    "SELECT * FROM flyway_schema_history", "CREATE ROLE someone", "CREATE DATABASE something"}) {
                assertThatThrownBy(() -> app.execute(forbidden)).as(forbidden)
                        .rootCause().message().containsAnyOf("permission denied", "must be owner");
            }
        }
    }
}
