package com.example.ragchat.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** The live proof of what the role can and cannot do is eval/least-privilege-2026-12-22/; these pin the rules. */
class AppRoleTest {

    @Test
    void theRoleGetsRowAccessAndNothingThatChangesTheSchema() {
        String all = String.join("\n", AppRole.grants("rag_app", "ragchat"));

        assertThat(all).contains("SELECT, INSERT, UPDATE, DELETE ON ALL TABLES")
                .contains("REVOKE ALL ON TABLE flyway_schema_history")
                .contains("ALTER DEFAULT PRIVILEGES")
                .doesNotContain("ALL PRIVILEGES").doesNotContain("GRANT ALL").doesNotContain("CREATE ON")
                .doesNotContain("TRUNCATE").doesNotContain("REFERENCES").doesNotContain("SUPERUSER");
    }

    @Test
    void aNameThatIsNotAPlainIdentifierNeverReachesTheDatabase() {
        DataSource dataSource = mock(DataSource.class);

        for (String bad : new String[] {null, "", "Rag", "rag-app", "x; DROP TABLE documents", "1abc"}) {
            assertThatThrownBy(() -> AppRole.grant(dataSource, bad, "secret")).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> AppRole.grant(dataSource, "rag_app", " ")).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(dataSource);
    }
}
