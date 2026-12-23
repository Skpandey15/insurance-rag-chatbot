package com.example.ragchat.store;

import static com.example.ragchat.testdb.Fixtures.EMBEDDER;
import static com.example.ragchat.testdb.Fixtures.document;
import static com.example.ragchat.testdb.Fixtures.oneChunk;
import static com.example.ragchat.testdb.Fixtures.vectorsFor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.ragchat.config.RetentionProperties;
import com.example.ragchat.ingest.Chunk;
import com.example.ragchat.testdb.RealDatabase;
import com.example.ragchat.web.ApiExceptionHandler;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/** The SQL of the service, run against a real Postgres: what no stand-in can tell us. */
class StoreDatabaseTest {

    static RealDatabase db;
    static JdbcTemplate jdbc;

    @BeforeAll
    static void start() {
        db = RealDatabase.create();
        jdbc = db.jdbc();
    }

    @AfterAll
    static void stop() {
        if (db != null) {
            db.close();
        }
    }

    @BeforeEach
    void emptyTables() {
        jdbc.execute("TRUNCATE feedback, messages, conversations, sessions, chunks, documents, token_usage CASCADE");
    }

    private static void index(String id, String state, String text) {
        List<Chunk> chunks = oneChunk(text);
        db.chunks().replaceDocument(document(id, "auto", state, text), chunks, vectorsFor(chunks));
    }

    private static List<String> found(String words, String state) {
        float[] q = EMBEDDER.embed(words);
        List<RetrievedChunk> all = new ArrayList<>(db.chunks().vectorSearch(q, state, "auto", 20));
        all.addAll(db.chunks().keywordSearch(words.replace(' ', '|'), q, state, "auto", 20));
        return all.stream().map(RetrievedChunk::docId).distinct().sorted().toList();
    }

    @Test
    void theMigrationsRunOnAnEmptyDatabaseAndAreNotRunAgain() {
        assertThat(Flyway.configure().dataSource(db.dataSource()).load().migrate().migrationsExecuted).isZero();
    }

    @Test
    void aSearchForOneStateNeverReturnsAnotherStatesDocument() {
        index("auto-ca", "CA", "collision deductible options in California");
        index("auto-tx", "TX", "collision deductible options in Texas");

        assertThat(found("collision deductible", "CA")).containsExactly("auto-ca");
        assertThat(found("collision deductible", "TX")).containsExactly("auto-tx");
    }

    @Test
    void theSameDocumentsGiveTheSameSearchResultsInWhateverOrderTheyWereIndexed() {
        // Forty passages with the same keyword score: without a tie-break, storage order decides which five make the cut.
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            ids.add("doc-" + (char) ('a' + i / 10) + (i % 10));
        }
        ids.forEach(id -> index(id, "CA", "towing is covered " + id));
        float[] q = EMBEDDER.embed("towing");
        List<String> before = db.chunks().keywordSearch("towing", q, "CA", "auto", 5).stream().map(RetrievedChunk::docId).toList();

        for (int i = ids.size() - 1; i >= 0; i -= 2) {
            index(ids.get(i), "CA", "towing is covered " + ids.get(i));
        }

        assertThat(db.chunks().keywordSearch("towing", q, "CA", "auto", 5)).extracting(RetrievedChunk::docId)
                .containsExactlyElementsOf(before);
    }

    @Test
    void aReplacedDocumentLosesItsOldText() {
        index("auto-ca", "CA", "rental cars are paid for thirty days");
        index("auto-ca", "CA", "rental cars are paid for forty days");

        assertThat(db.chunks().activeChunks()).extracting(RetrievedChunk::text).containsExactly("rental cars are paid for forty days");
    }

    @Test
    void aReplacementThatFailsHalfWayLeavesTheOldDocument() {
        index("auto-ca", "CA", "the old text");
        List<Chunk> chunks = oneChunk("the new text");

        assertThatThrownBy(() -> db.chunks().replaceDocument(document("auto-ca", "auto", "CA", "new"), chunks,
                List.of(new float[] {1f, 2f})))   // a vector of the wrong size: the insert fails after the delete
                .isInstanceOf(RuntimeException.class);

        assertThat(db.chunks().activeChunks()).extracting(RetrievedChunk::text).containsExactly("the old text");
    }

    @Test
    void aDocumentThatLeftTheFolderIsNoLongerFound() {
        index("auto-ca", "CA", "collision deductible");
        index("auto-old", "CA", "collision deductible from last year");

        assertThat(db.chunks().archiveMissing(Set.of("auto-ca"))).isEqualTo(1);

        assertThat(found("collision deductible", "CA")).containsExactly("auto-ca");
    }

    @Test
    void tokensAddedByManyThreadsAtOnceAreAllCounted() throws Exception {
        JdbcTokenLedger ledger = new JdbcTokenLedger(jdbc);
        LocalDate day = LocalDate.of(2026, 1, 1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> adds = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                adds.add(pool.submit(() -> ledger.add(day, 3)));
            }
            for (Future<?> f : adds) {
                f.get();
            }
        }
        assertThat(ledger.total(day)).isEqualTo(600);
    }

    private static void turn(String conversation, String message, int ageDays) {
        ConversationRepository conversations = new ConversationRepository(jdbc);
        conversations.ensureConversation(conversation, "CA", "auto", null);
        conversations.saveMessage(message, conversation, "assistant", "an answer", List.of(1L), "ANSWER", "none", 0, 0, 1);
        conversations.saveFeedback(message, -1, "not helpful");
        jdbc.update("UPDATE messages SET created_at = now() - make_interval(days => ?) WHERE msg_id = ?", ageDays, message);
        jdbc.update("UPDATE conversations SET created_at = now() - make_interval(days => ?) WHERE conv_id = ?", ageDays, conversation);
    }

    private static int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private static RetentionService retention() {
        return new RetentionService(jdbc, new RetentionProperties(2, 100, 60, 5), db.transactions());
    }

    @Test
    void thePurgeRemovesWhatIsOlderThanTheLimitAndKeepsTheRest() {
        turn("old", "m-old", 3);
        turn("new", "m-new", 1);

        RetentionService.Report removed = retention().purgeOlderThan(2);

        assertThat(removed.messages()).isEqualTo(1);
        assertThat(removed.feedback()).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT msg_id FROM messages", String.class)).containsExactly("m-new");
        assertThat(count("conversations")).isEqualTo(1);
        assertThat(count("feedback")).isEqualTo(1);
    }

    @Test
    void erasingAConversationRemovesEverythingAboutItAndNothingElse() {
        turn("one", "m-one", 0);
        turn("two", "m-two", 0);

        retention().eraseConversation("one");

        assertThat(jdbc.queryForList("SELECT msg_id FROM messages", String.class)).containsExactly("m-two");
        assertThat(jdbc.queryForList("SELECT msg_id FROM feedback", String.class)).containsExactly("m-two");
        assertThat(jdbc.queryForList("SELECT conv_id FROM conversations", String.class)).containsExactly("two");
    }

    @Test
    void operatorActionsAreListedNewestFirst() {
        AdminAuditRepository audit = new AdminAuditRepository(jdbc);
        audit.record("olga", "PUT /v1/admin/mode", "mode SEARCH_ONLY", 200);
        audit.record("victor", "GET /v1/admin/reviews", null, 200);

        assertThat(audit.latest(10)).extracting(AdminAuditRepository.Entry::actor).containsExactly("victor", "olga");
        assertThat(audit.latest(1)).singleElement().extracting(AdminAuditRepository.Entry::detail).isNull();
    }

    @Test
    void onlyOneHolderOfAnAdvisoryLockAtATime() {
        var inside = AdvisoryLock.runExclusively(db.dataSource(), 42L, "testing", () ->
                AdvisoryLock.runExclusively(db.dataSource(), 42L, "testing", () -> "second"));

        assertThat(inside).isPresent();
        assertThat(inside.get()).isEmpty();
        assertThat(AdvisoryLock.runExclusively(db.dataSource(), 42L, "testing", () -> "after")).contains("after");
    }

    @Test
    void aStatementThatRunsPastTheTimeoutIsCancelledByTheDatabase() {
        long started = System.nanoTime();

        assertThatThrownBy(() -> jdbc.execute("SELECT pg_sleep(20)")).isInstanceOf(TransientDataAccessException.class);   // answered 503

        assertThat((System.nanoTime() - started) / 1_000_000).isBetween(4_000L, 12_000L);
    }

    @Test
    void waitingTooLongForALockIsRecognisedAsSuch() throws Exception {
        jdbc.update("INSERT INTO token_usage (day, tokens) VALUES ('2026-01-01', 1)");
        try (Connection holder = db.dataSource().getConnection(); Statement s = holder.createStatement()) {
            holder.setAutoCommit(false);
            s.execute("UPDATE token_usage SET tokens = 2");

            assertThatThrownBy(() -> jdbc.update("UPDATE token_usage SET tokens = 3"))
                    .satisfies(e -> assertThat(ApiExceptionHandler.isLockTimeout(e)).as(e.toString()).isTrue());   // answered 503
            holder.rollback();
        }
    }
}
