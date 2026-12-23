package com.example.ragchat.ingest;

import static com.example.ragchat.testdb.Fixtures.EMBEDDER;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.config.AppProperties;
import com.example.ragchat.embed.Embedder;
import com.example.ragchat.testdb.RealDatabase;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A document update goes live only if it passes its check, and then all of it: shown on a real database. */
class IngestionServiceDatabaseTest {

    static RealDatabase db;

    @TempDir
    Path docs;

    private final IndexStatus status = new IndexStatus();
    private final List<String> checks = new ArrayList<>();
    private Supplier<IndexCheck.Verdict> verdict = () -> new IndexCheck.Verdict(true, "fine");

    /** Fails for a text that says so, and returns a vector of the wrong size for another: a failure inside the database. */
    private static final Embedder EMBEDDING = new Embedder() {
        @Override
        public float[] embed(String text) {
            if (text.contains("cannot-embed")) {
                throw new IllegalStateException("model failure");
            }
            return text.contains("short-vector") ? new float[] {1f} : EMBEDDER.embed(text);
        }

        @Override
        public int dimension() {
            return 384;
        }

        @Override
        public String modelName() {
            return "test";
        }
    };

    @BeforeAll
    static void start() {
        db = RealDatabase.create();
    }

    @AfterAll
    static void stop() {
        if (db != null) {
            db.close();
        }
    }

    @BeforeEach
    void empty() {
        db.jdbc().execute("TRUNCATE chunks, documents CASCADE");
    }

    private IngestionService service(boolean checkUpdates) {
        AppProperties props = new AppProperties(docs.toString(), null, null, null, false, null, null, null, null, null, null);
        IndexCheck check = () -> {
            checks.add("checked");
            return verdict.get();
        };
        return new IngestionService(props, new DocumentLoader(), new Chunker(150, 25), EMBEDDING, db.chunks(),
                new IngestLock(db.dataSource()), check, db.transactions(), status, checkUpdates);
    }

    private IngestionService.IngestReport index() {
        return service(true).ingest(false);
    }

    private void write(String id, String text) {
        try {
            Files.writeString(docs.resolve(id + ".md"),
                    "---\ntitle: " + id + "\nproduct: auto\nstate: CA\n---\n\n## Cover\n\n" + text + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void remove(String id) throws IOException {
        Files.delete(docs.resolve(id + ".md"));
    }

    /** What a customer would be answered from: the words of each active document. */
    private static List<String> serving() {
        return db.jdbc().queryForList("SELECT d.doc_id || ': ' || c.text FROM chunks c JOIN documents d ON d.doc_id = c.doc_id "
                + "WHERE d.status = 'ACTIVE' ORDER BY d.doc_id, c.ordinal", String.class);
    }

    /** Two documents already live, and an update that changes one, removes one and adds one. */
    private void liveThenEdited() throws IOException {
        write("rental", "thirty days");
        write("towing", "fifty miles");
        index();
        write("rental", "ninety days");
        remove("towing");
        write("glass", "windscreens");
    }

    @Test
    void theFirstIndexIsStoredWithoutBeingChecked() {
        write("rental", "thirty days");
        verdict = () -> new IndexCheck.Verdict(false, "would fail");

        IngestionService.IngestReport report = index();

        assertThat(report.ingested()).isEqualTo(1);
        assertThat(checks).isEmpty();
        assertThat(serving()).containsExactly("rental: thirty days");
    }

    @Test
    void anUpdateThatPassesGoesLiveWhole() throws IOException {
        liveThenEdited();

        IngestionService.IngestReport report = index();

        assertThat(report.rejected()).isNull();
        assertThat(report.ingested()).isEqualTo(2);
        assertThat(report.archived()).isEqualTo(1);
        assertThat(serving()).containsExactly("glass: windscreens", "rental: ninety days");
        assertThat(status.rejection()).isNull();
    }

    @Test
    void anUpdateThatFailsChangesNothingAtAll() throws IOException {
        liveThenEdited();
        verdict = () -> new IndexCheck.Verdict(false, "3 golden questions failed");

        IngestionService.IngestReport report = index();

        assertThat(report.rejected()).isEqualTo("3 golden questions failed");
        assertThat(report.ingested()).isZero();
        assertThat(report.archived()).isZero();
        assertThat(serving()).containsExactly("rental: thirty days", "towing: fifty miles");
        assertThat(status.rejection()).isEqualTo("3 golden questions failed");
    }

    @Test
    void theCheckSeesTheNewTextWhileEveryoneElseStillSeesTheOld() throws IOException {
        liveThenEdited();
        List<String> inside = new ArrayList<>();
        List<String> outside = new ArrayList<>();
        verdict = () -> {
            inside.addAll(serving());                                   // the update's own transaction
            try (var other = db.dataSource().getConnection();           // any other caller
                    var rows = other.createStatement().executeQuery(
                            "SELECT c.text FROM chunks c JOIN documents d ON d.doc_id = c.doc_id WHERE d.status = 'ACTIVE' ORDER BY 1")) {
                while (rows.next()) {
                    outside.add(rows.getString(1));
                }
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
            return new IndexCheck.Verdict(true, "fine");
        };

        index();

        assertThat(inside).containsExactly("glass: windscreens", "rental: ninety days");
        assertThat(outside).containsExactly("fifty miles", "thirty days");
    }

    @Test
    void aCheckThatBreaksChangesNothing() throws IOException {
        liveThenEdited();
        verdict = () -> {
            throw new IllegalStateException("search is broken");
        };

        assertThat(index().rejected()).contains("search is broken");
        assertThat(serving()).containsExactly("rental: thirty days", "towing: fifty miles");
    }

    @Test
    void oneDocumentThatCannotBePreparedStopsTheWholeUpdate() throws IOException {
        liveThenEdited();
        write("broken", "cannot-embed");

        IngestionService.IngestReport report = index();

        assertThat(report.rejected()).contains("broken: model failure");
        assertThat(checks).isEmpty();
        assertThat(serving()).containsExactly("rental: thirty days", "towing: fifty miles");
    }

    @Test
    void aDatabaseErrorHalfWayThroughChangesNothing() throws IOException {
        liveThenEdited();
        write("zz-last", "short-vector");   // sorted last: the others are already written when this one fails

        assertThat(index().rejected()).contains("could not be applied");
        assertThat(serving()).containsExactly("rental: thirty days", "towing: fifty miles");
    }

    @Test
    void documentsThatCannotBeReadAtAllAreReportedAsARefusedUpdate() throws IOException {
        write("rental", "thirty days");
        index();
        Files.writeString(docs.resolve("bad-date.md"), "---\neffective_date: next year\n---\ntext\n");

        assertThat(index().rejected()).contains("could not be read");
        assertThat(status.rejection()).isNotNull();
        assertThat(serving()).containsExactly("rental: thirty days");
    }

    @Test
    void whenNothingChangedNothingIsCheckedAndAnEarlierRefusalIsCleared() throws IOException {
        write("rental", "thirty days");
        index();
        write("rental", "ninety days");
        verdict = () -> new IndexCheck.Verdict(false, "no");
        index();
        write("rental", "thirty days");   // the change is taken back, as a rollback of the release would
        checks.clear();

        IngestionService.IngestReport report = index();

        assertThat(report.unchanged()).isEqualTo(1);
        assertThat(checks).isEmpty();
        assertThat(status.rejection()).isNull();
    }

    @Test
    void withTheCheckSwitchedOffAnUpdateIsAppliedUnchecked() throws IOException {
        liveThenEdited();
        verdict = () -> new IndexCheck.Verdict(false, "would fail");

        service(false).ingest(false);

        assertThat(checks).isEmpty();
        assertThat(serving()).containsExactly("glass: windscreens", "rental: ninety days");
    }
}
