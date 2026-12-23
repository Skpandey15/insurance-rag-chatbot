package com.example.ragchat.ops;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The database user the service runs as. It may read and write rows in the application's tables and nothing else: it cannot
 * create, alter or drop anything, manage users, or touch the migration history.
 */
final class AppRole {

    private static final Logger log = LoggerFactory.getLogger(AppRole.class);
    private static final Pattern NAME = Pattern.compile("[a-z_][a-z0-9_]{0,62}");
    private static final long LOCK = 0x5241475f524f4cL;   // "RAG_ROL": instances starting together take turns

    private AppRole() {}

    /** Creates the user if needed and brings its password and rights up to date. Safe to run at every start. */
    static void grant(DataSource dataSource, String role, String password) {
        if (role == null || !NAME.matcher(role).matches()) {
            throw new IllegalArgumentException("app.db.app-user must be lower-case letters, digits and underscores");
        }
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("app.db.app-password must not be empty");
        }
        try (Connection connection = dataSource.getConnection(); Statement sql = connection.createStatement()) {
            if (role.equals(single(connection, "SELECT current_user::text", null))) {
                throw new IllegalArgumentException("app.db.app-user must differ from the owner this runs as");
            }
            sql.execute("SELECT pg_advisory_lock(" + LOCK + ")");
            try {
                if (single(connection, "SELECT rolname::text FROM pg_roles WHERE rolname = ?", role) == null) {
                    sql.execute("CREATE ROLE " + role);
                }
                // ALTER ROLE takes no bind parameters, so let the server quote the password.
                sql.execute("ALTER ROLE " + role + " WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD "
                        + single(connection, "SELECT quote_literal(?)", password));
                for (String statement : grants(role, single(connection, "SELECT quote_ident(current_database())", null))) {
                    sql.execute(statement);
                }
            } finally {
                sql.execute("SELECT pg_advisory_unlock(" + LOCK + ")");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("could not set up the database user " + role + ": " + e.getSQLState(), e);
        }
        log.info("Database user {} is ready: rows only, no schema changes", role);
    }

    /** What the role may do, applied to what exists and to what later migrations create. */
    static List<String> grants(String role, String database) {
        return List.of(
                "GRANT CONNECT ON DATABASE " + database + " TO " + role,
                "GRANT USAGE ON SCHEMA public TO " + role,
                "GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO " + role,
                "GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO " + role,
                "REVOKE ALL ON TABLE flyway_schema_history FROM " + role,
                "REVOKE UPDATE, DELETE ON TABLE admin_audit FROM " + role,   // what was recorded stays recorded
                "ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO " + role,
                "ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT USAGE, SELECT ON SEQUENCES TO " + role);
    }

    private static String single(Connection connection, String query, String argument) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            if (argument != null) {
                statement.setString(1, argument);
            }
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        }
    }
}
