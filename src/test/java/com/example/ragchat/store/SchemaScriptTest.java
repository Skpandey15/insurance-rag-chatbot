package com.example.ragchat.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

/**
 * Guards the shape of schema.sql, which only a live database really exercises. The live proof (a held write lock, the old
 * script waiting 17 s and the new one 0.1 s, same catalog as before, an old database upgraded) is in eval/schema-lock-2026-12-21/.
 *
 * It splits the file with the same splitter spring.sql.init uses (semicolons, outside quotes and comments), so a statement
 * the splitter would cut in half shows up here instead of as a failed start.
 */
class SchemaScriptTest {

    /**
     * The statements spring.sql.init would send to the database: the script goes through the same ScriptUtils.executeSqlScript
     * Spring Boot calls, against a stand-in connection that only records what it is asked to run.
     */
    private static List<String> statements() {
        List<String> sent = new ArrayList<>();
        ClassLoader cl = SchemaScriptTest.class.getClassLoader();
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
        ScriptUtils.executeSqlScript(connection, new ClassPathResource("schema.sql"));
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
}
