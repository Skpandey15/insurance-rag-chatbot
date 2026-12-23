package com.example.ragchat.testdb;

import com.example.ragchat.store.ChunkRepository;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * A throwaway database on a REAL Postgres with pgvector, migrated by the same Flyway scripts the service runs, and dropped when
 * the test class is done. Connections carry the service's own statement and lock timeouts.
 *
 * <p>The server comes from {@code TEST_DB_URL} (a JDBC URL of any existing database on it), {@code TEST_DB_USER} and
 * {@code TEST_DB_PASSWORD}; the user must be allowed to create databases and roles. Without {@code TEST_DB_URL} these tests are
 * skipped on a developer's machine and FAIL in CI, so they cannot quietly stop running there.
 *
 * <p>It only ever touches a database it created itself, so pointing it at a server that has other databases is safe.
 */
public final class RealDatabase implements AutoCloseable {

    private final String serverUrl;
    private final String user;
    private final String password;
    private final String name;
    private final HikariDataSource dataSource;
    private final AnnotationConfigApplicationContext context;

    private RealDatabase(String serverUrl, String user, String password) {
        this.serverUrl = serverUrl;
        this.user = user;
        this.password = password;
        this.name = "ragtest_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        onServer("CREATE DATABASE " + name);
        this.dataSource = pool(user, password);
        Flyway.configure().dataSource(dataSource).load().migrate();
        this.context = new AnnotationConfigApplicationContext();
        context.registerBean(DataSource.class, () -> dataSource);
        context.register(Wiring.class);
        context.refresh();
    }

    public static RealDatabase create() {
        String url = System.getenv("TEST_DB_URL");
        if (url == null || url.isBlank()) {
            if ("true".equals(System.getenv("CI"))) {
                Assertions.fail("CI must run the database tests: set TEST_DB_URL (see .github/workflows/ci.yml)");
            }
            Assumptions.abort("TEST_DB_URL is not set: database tests skipped");
        }
        return new RealDatabase(url, env("TEST_DB_USER", "rag"), env("TEST_DB_PASSWORD", "rag"));
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? fallback : v;
    }

    /** A new pool on this database for the given login, with the service's connection settings. The caller closes it. */
    public HikariDataSource pool(String login, String secret) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url(name));
        config.setUsername(login);
        config.setPassword(secret);
        config.setMaximumPoolSize(12);
        config.addDataSourceProperty("options", "-c statement_timeout=5000 -c lock_timeout=3000");
        return new HikariDataSource(config);
    }

    public DataSource dataSource() {
        return dataSource;
    }

    public JdbcTemplate jdbc() {
        return context.getBean(JdbcTemplate.class);
    }

    public PlatformTransactionManager transactions() {
        return context.getBean(PlatformTransactionManager.class);
    }

    /** The real repository, with its {@code @Transactional} methods really transactional. */
    public ChunkRepository chunks() {
        return context.getBean(ChunkRepository.class);
    }

    /** Runs a statement on the server, outside this database (CREATE/DROP DATABASE, roles). */
    public void onServer(String sql) {
        try (Connection c = DriverManager.getConnection(serverUrl, user, password); Statement s = c.createStatement()) {
            s.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("test database server: " + e.getMessage(), e);
        }
    }

    public String name() {
        return name;
    }

    private String url(String database) {
        int slash = serverUrl.lastIndexOf('/');
        int query = serverUrl.indexOf('?', slash);
        return serverUrl.substring(0, slash + 1) + database + (query < 0 ? "" : serverUrl.substring(query));
    }

    @Override
    public void close() {
        context.close();
        dataSource.close();
        onServer("DROP DATABASE " + name + " WITH (FORCE)");
    }

    @Configuration
    @EnableTransactionManagement
    static class Wiring {
        @Bean
        JdbcTemplate jdbcTemplate(DataSource dataSource) {
            return new JdbcTemplate(dataSource);
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        ChunkRepository chunkRepository(JdbcTemplate jdbc) {
            return new ChunkRepository(jdbc);
        }
    }
}
