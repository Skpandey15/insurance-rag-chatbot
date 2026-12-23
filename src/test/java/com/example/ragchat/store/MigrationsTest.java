package com.example.ragchat.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.init.ScriptUtils;

/**
 * Guards the shape of the Flyway migrations, which only a live database really exercises. The live proof for V1 (a held write lock,
 * the old script waiting 17 s and the new one 0.1 s, same catalog as before, an old database upgraded) is in
 * eval/schema-lock-2026-12-21/, and for Flyway running it on real databases (fresh, existing, old, two pods at once, a held lock, an
 * edited migration) in eval/flyway-2026-12-21/.
 *
 * It splits V1 with Spring's script splitter (semicolons, outside quotes and comments; Flyway's own splitter is not a public API),
 * so a statement a splitter would cut in half shows up here instead of as a failed start. The single-quoted function bodies are what
 * make both splitters agree.
 */
class MigrationsTest {

    private static final String V1 = "db/migration/V1__baseline.sql";

    /**
     * The statements the script sends to the database: it goes through ScriptUtils.executeSqlScript against a stand-in connection
     * that only records what it is asked to run.
     */
    private static List<String> statements() {
        List<String> sent = new ArrayList<>();
        ClassLoader cl = MigrationsTest.class.getClassLoader();
        Statement statement = (Statement) Proxy.newProxyInstance(cl, new Class<?>[] {Statement.class}, (proxy, method, args) -> {
            if (method.getName().equals("execute")) {
                sent.add((String) args[0]);
                return false;
            }
            if (method.getName().equals("getUpdateCount")) {
                return -1;   // JDBC's "no more results": Spring loops until it sees this, so a default 0 would never end
            }
            return defaultFor(method.getReturnType());
        });
        Connection connection = (Connection) Proxy.newProxyInstance(cl, new Class<?>[] {Connection.class}, (proxy, method, args) ->
                method.getName().equals("createStatement") ? statement : defaultFor(method.getReturnType()));
        ScriptUtils.executeSqlScript(connection, new ClassPathResource(V1));
        return sent;
    }

    private static Object defaultFor(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        return null;
    }

    @Test
    void theHelperFunctionBodiesSurviveTheSplitter() {
        List<String> helpers = statements().stream().filter(s -> s.startsWith("CREATE OR REPLACE FUNCTION pg_temp.ensure_")).toList();
        assertThat(helpers).as("ensure_index and ensure_column").hasSize(2);
        for (String h : helpers) {
            assertThat(h).as("body kept whole, including the statement inside it").contains("EXECUTE ddl;").endsWith("END'");
        }
    }

    @Test
    void noStatementIsCutInsideAQuote() {
        for (String s : statements()) {
            long quotes = s.chars().filter(c -> c == '\'').count();
            assertThat(quotes % 2).as("balanced single quotes in: " + abbreviate(s)).isZero();
        }
    }

    @Test
    void columnsAndIndexesAreNotCreatedWithIfNotExists() {
        // Those forms take a table lock on every start even when the object exists (measured 2026-12-21), so they must go
        // through the catalog-checking helpers instead.
        Pattern naive = Pattern.compile("(?i)^(ALTER TABLE .* ADD COLUMN IF NOT EXISTS|CREATE (UNIQUE )?INDEX IF NOT EXISTS)");
        for (String s : statements()) {
            assertThat(naive.matcher(s).find()).as("naive IF NOT EXISTS in: " + abbreviate(s)).isFalse();
        }
    }

    @Test
    void theNameCheckedIsTheNameCreated() {
        Pattern index = Pattern.compile("^SELECT pg_temp\\.ensure_index\\('(\\w+)',\\s*'CREATE INDEX (\\w+) ON ");
        Pattern column = Pattern.compile("^SELECT pg_temp\\.ensure_column\\('(\\w+)',\\s*'(\\w+)',\\s*'ALTER TABLE (\\w+) ADD COLUMN (\\w+) ");
        int indexes = 0;
        int columns = 0;
        for (String s : statements()) {
            if (s.startsWith("SELECT pg_temp.ensure_index")) {
                Matcher m = index.matcher(s);
                assertThat(m.find()).as("well-formed call: " + abbreviate(s)).isTrue();
                assertThat(m.group(1)).as("index checked vs index created").isEqualTo(m.group(2));
                indexes++;
            } else if (s.startsWith("SELECT pg_temp.ensure_column")) {
                Matcher m = column.matcher(s);
                assertThat(m.find()).as("well-formed call: " + abbreviate(s)).isTrue();
                assertThat(m.group(1)).as("table checked vs table altered").isEqualTo(m.group(3));
                assertThat(m.group(2)).as("column checked vs column added").isEqualTo(m.group(4));
                columns++;
            }
        }
        assertThat(indexes).as("index calls found").isGreaterThanOrEqualTo(10);
        assertThat(columns).as("column calls found").isGreaterThanOrEqualTo(3);
    }

    private static String abbreviate(String s) {
        return s.length() <= 90 ? s : s.substring(0, 90) + "...";
    }

    private static String v1Text() throws Exception {
        return new String(new ClassPathResource(V1).getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    @Test
    void limitsAreRaisedForTheTransactionOnlyAndNeverForTheSession() throws Exception {
        // Flyway runs the migration on a pooled connection. A plain SET would stay on it after the migration and give the next
        // customer request a 120 s statement limit instead of 5 s; SET LOCAL ends with the transaction.
        String sql = v1Text();
        int local = sql.indexOf("SET LOCAL statement_timeout");
        int firstDdl = sql.indexOf("CREATE OR REPLACE FUNCTION");
        assertThat(local).as("raised before any work").isPositive().isLessThan(firstDdl);
        assertThat(sql).contains("SET LOCAL lock_timeout");
        assertThat(sql).as("no session-level SET").doesNotContainPattern("(?im)^\\s*SET\\s+(SESSION\\s+)?(statement_timeout|lock_timeout)");
        assertThat(sql).as("Flyway serialises instances; a session lock here would only be one more thing to leak")
                .doesNotContain("pg_advisory_lock");
    }

    @Test
    void migrationFilesAreNamedAndNumberedSoFlywayCanOrderThemAndNothingIsUndoOrRepeatable() throws Exception {
        var found = new PathMatchingResourcePatternResolver().getResources("classpath*:db/migration/*");
        List<Integer> versions = new ArrayList<>();
        Pattern name = Pattern.compile("^V(\\d+)__[a-z0-9_]+\\.sql$");
        for (var r : found) {
            Matcher m = name.matcher(r.getFilename());
            assertThat(m.matches()).as("migration file name: " + r.getFilename()
                    + " (V<number>__<lower_case_words>.sql; no undo U__ and no repeatable R__ files)").isTrue();
            versions.add(Integer.parseInt(m.group(1)));
        }
        java.util.Collections.sort(versions);
        for (int i = 0; i < versions.size(); i++) {
            assertThat(versions.get(i)).as("versions are 1, 2, 3 ... with no gap and no duplicate").isEqualTo(i + 1);
        }
        assertThat(versions).isNotEmpty();
    }

    /**
     * An applied migration is immutable: Flyway refuses to start when its checksum changed. This pins V1 so the failure shows up in the
     * unit tests, not in the first pod that starts after the merge. To add a migration, add a file and a line to this map; never edit
     * an existing line (a different checksum here means a file that real databases have already run was changed).
     */
    @Test
    void appliedMigrationsAreNotEdited() throws Exception {
        // V3 seeded one row for a backup job that was removed on 2026-12-23. Databases have run it, so the file stays.
        java.util.Map<String, String> pinned = java.util.Map.of(
                "V1__baseline.sql", "564c9fb2ac0de7491e1001498819914b5e33ea4fd2743580e4c17ea4277ef69f",
                "V2__shared_budget_and_service_mode.sql", "6278caa4d4cbdb26c457432d2c4e7f6d4e061c57a16b238ee487d49ad7e61746",
                "V3__backup_heartbeat.sql", "81960e1d39797f96aed73cee01e8d2e6605a869f3445f3f82ac05d0c0d95ce98",
                "V5__admin_audit.sql", "3f7c28a551e26d8f5084b5c4ac476a823777d6863d33402eac95b2e96afabf71",
                "V4__review_queue.sql", "a10c9fc27e2039533dc01a5e6f090338e8b3b70d70a6900bebfa01e425682ec7");
        for (var e : pinned.entrySet()) {
            byte[] bytes = new ClassPathResource("db/migration/" + e.getKey()).getInputStream().readAllBytes();
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            assertThat(sha).as(e.getKey() + " was edited after it was pinned: add a new migration instead").isEqualTo(e.getValue());
        }
        var all = new PathMatchingResourcePatternResolver().getResources("classpath*:db/migration/*.sql");
        assertThat(all).as("every migration file has a pinned line above").hasSize(pinned.size());
    }

    @Test
    void thereIsExactlyOneSourceOfTheSchema() {
        assertThat(new ClassPathResource("schema.sql").exists()).as("the old script must stay gone: it would be a second source of truth").isFalse();
    }

    @Test
    void flywayIsConfiguredToUpgradeExistingDatabasesAndToRefuseTamperingAndClean() {
        var yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        var p = yaml.getObject();
        assertThat(p.getProperty("spring.sql.init.mode")).as("the old script runner is off").isEqualTo("never");
        assertThat(p.getProperty("spring.flyway.locations")).isEqualTo("classpath:db/migration");
        // An existing database has tables but no history: baseline it at 0 so that V1 (idempotent) runs on it once.
        assertThat(p.getProperty("spring.flyway.baseline-on-migrate")).isEqualTo("true");
        assertThat(p.getProperty("spring.flyway.baseline-version")).isEqualTo("0");
        assertThat(p.getProperty("spring.flyway.validate-on-migrate")).isEqualTo("true");
        assertThat(p.getProperty("spring.flyway.out-of-order")).isEqualTo("false");
        assertThat(p.getProperty("spring.flyway.clean-disabled")).as("flyway clean would drop everything").isEqualTo("true");
        assertThat(Integer.parseInt(p.getProperty("spring.flyway.lock-retry-count")))
                .as("a second pod must be willing to wait out a slow first migration (one try a second)").isGreaterThanOrEqualTo(120);
    }
}
