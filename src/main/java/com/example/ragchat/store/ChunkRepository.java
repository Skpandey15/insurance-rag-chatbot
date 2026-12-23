package com.example.ragchat.store;

import com.example.ragchat.ingest.Chunk;
import com.example.ragchat.ingest.ParsedDocument;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** All SQL for documents and chunks. Plain JdbcTemplate on purpose: the SQL IS the interesting part. */
@Repository
public class ChunkRepository {

    private static final String SELECT_COLUMNS =
            "c.chunk_id, c.doc_id, d.title, c.section_path, c.text, c.product, c.state";

    private final JdbcTemplate jdbc;

    public ChunkRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---------------------------------------------------------------- ingestion

    public Optional<String> findHash(String docId) {
        return jdbc.queryForList("SELECT content_hash FROM documents WHERE doc_id = ? AND status = 'ACTIVE'", String.class, docId)
                .stream()
                .findFirst();
    }

    public Set<String> activeDocIds() {
        return new HashSet<>(jdbc.queryForList("SELECT doc_id FROM documents WHERE status = 'ACTIVE'", String.class));
    }

    /** Replaces one document and all its chunks atomically: readers never see a half-updated document. */
    @Transactional
    public void replaceDocument(ParsedDocument d, List<Chunk> chunks, List<float[]> vectors) {
        MaintenanceTimeouts.relax(jdbc);   // indexing is batch work, not a customer request (see MaintenanceTimeouts)
        jdbc.update(
                """
                INSERT INTO documents (doc_id, title, product, state, doc_type, version, effective_date,
                                       source_path, content_hash, status, ingested_at)
                VALUES (?, ?, ?, ?, ?, ?, ?::date, ?, ?, 'ACTIVE', now())
                ON CONFLICT (doc_id) DO UPDATE SET
                    title = EXCLUDED.title, product = EXCLUDED.product, state = EXCLUDED.state,
                    doc_type = EXCLUDED.doc_type, version = EXCLUDED.version,
                    effective_date = EXCLUDED.effective_date, source_path = EXCLUDED.source_path,
                    content_hash = EXCLUDED.content_hash, status = 'ACTIVE', ingested_at = now()
                """,
                d.docId(), d.title(), d.product(), d.state(), d.docType(), d.version(),
                d.effectiveDate() == null ? null : d.effectiveDate().toString(),
                d.sourcePath(), d.contentHash());

        jdbc.update("DELETE FROM chunks WHERE doc_id = ?", d.docId());

        jdbc.batchUpdate(
                """
                INSERT INTO chunks (doc_id, ordinal, section_path, text, token_count, product, state, embedding)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?::vector)
                """,
                new BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(PreparedStatement ps, int i) throws SQLException {
                        Chunk c = chunks.get(i);
                        ps.setString(1, d.docId());
                        ps.setInt(2, c.ordinal());
                        ps.setString(3, c.sectionPath());
                        ps.setString(4, c.text());
                        ps.setInt(5, c.tokenCount());
                        ps.setString(6, d.product());
                        ps.setString(7, d.state());
                        ps.setString(8, toVectorLiteral(vectors.get(i)));
                    }

                    @Override
                    public int getBatchSize() {
                        return chunks.size();
                    }
                });
    }

    /** Documents that disappeared from the source folder are archived (kept for audit, never retrieved). */
    public int archiveMissing(Set<String> presentDocIds) {
        return jdbc.update(
                con -> {
                    PreparedStatement ps = con.prepareStatement(
                            "UPDATE documents SET status = 'ARCHIVED' WHERE status = 'ACTIVE' AND NOT (doc_id = ANY (?))");
                    ps.setArray(1, con.createArrayOf("text", presentDocIds.toArray()));
                    return ps;
                });
    }

    // ---------------------------------------------------------------- search

    /** Nearest neighbours by cosine distance, restricted by state/product metadata BEFORE ranking. */
    public List<RetrievedChunk> vectorSearch(float[] query, String state, String product, int limit) {
        String vec = toVectorLiteral(query);
        List<Object> args = new ArrayList<>();
        args.add(vec);
        StringBuilder sql = new StringBuilder("SELECT " + SELECT_COLUMNS + ", 1 - (c.embedding <=> ?::vector) AS sim "
                + "FROM chunks c JOIN documents d ON d.doc_id = c.doc_id WHERE d.status = 'ACTIVE'");
        appendFilters(sql, args, state, product);
        sql.append(" ORDER BY c.embedding <=> ?::vector LIMIT ?");
        args.add(vec);
        args.add(limit);
        return jdbc.query(sql.toString(), (rs, n) -> map(rs), args.toArray());
    }

    /**
     * Keyword (full-text) search. Terms are OR-ed so a long natural-language question still matches; ts_rank_cd
     * rewards chunks that contain more of the terms close together. Catches exact terms embeddings can miss.
     */
    public List<RetrievedChunk> keywordSearch(String orTsQuery, float[] query, String state, String product, int limit) {
        if (orTsQuery == null || orTsQuery.isBlank()) {
            return List.of();
        }
        List<Object> args = new ArrayList<>();
        args.add(toVectorLiteral(query));
        args.add(orTsQuery);
        StringBuilder sql = new StringBuilder("SELECT " + SELECT_COLUMNS + ", 1 - (c.embedding <=> ?::vector) AS sim "
                + "FROM chunks c JOIN documents d ON d.doc_id = c.doc_id, to_tsquery('english', ?) AS tq "
                + "WHERE d.status = 'ACTIVE' AND c.tsv @@ tq");
        appendFilters(sql, args, state, product);
        // Keyword scores tie a lot (many passages match one common word). Without a tie-break the rows come back in storage
        // order, so which tied passages make the cut changed whenever a document was indexed again. Among equals the nearer
        // in meaning goes first, then the document's own order; never the row id, which is new after every re-index.
        sql.append(" ORDER BY ts_rank_cd(c.tsv, tq) DESC, c.embedding <=> ?::vector, c.doc_id, c.ordinal LIMIT ?");
        args.add(toVectorLiteral(query));
        args.add(limit);
        return jdbc.query(sql.toString(), (rs, n) -> map(rs), args.toArray());
    }

    private static void appendFilters(StringBuilder sql, List<Object> args, String state, String product) {
        if (state != null && !state.isBlank()) {
            sql.append(" AND c.state IN (?, 'ALL')");
            args.add(state.trim().toUpperCase());
        }
        if (product != null && !product.isBlank()) {
            sql.append(" AND c.product IN (?, 'all')");
            args.add(product.trim().toLowerCase());
        }
    }

    private static RetrievedChunk map(java.sql.ResultSet rs) throws SQLException {
        return new RetrievedChunk(
                rs.getLong("chunk_id"),
                rs.getString("doc_id"),
                rs.getString("title"),
                rs.getString("section_path"),
                rs.getString("text"),
                rs.getString("product"),
                rs.getString("state"),
                rs.getDouble("sim"),
                0.0);
    }

    /** Every chunk of every active document (no similarity). Used for corpus-wide statistics. */
    public List<RetrievedChunk> activeChunks() {
        return jdbc.query("SELECT " + SELECT_COLUMNS + ", 0.0 AS sim FROM chunks c JOIN documents d ON d.doc_id = c.doc_id "
                + "WHERE d.status = 'ACTIVE' ORDER BY c.chunk_id", (rs, n) -> map(rs));
    }

    // ---------------------------------------------------------------- stats

    public Map<String, Object> stats() {
        Long docs = jdbc.queryForObject("SELECT count(*) FROM documents WHERE status = 'ACTIVE'", Long.class);
        Long chunks = jdbc.queryForObject(
                "SELECT count(*) FROM chunks c JOIN documents d ON d.doc_id = c.doc_id WHERE d.status = 'ACTIVE'", Long.class);
        return Map.of("activeDocuments", docs == null ? 0 : docs, "activeChunks", chunks == null ? 0 : chunks);
    }

    static String toVectorLiteral(float[] v) {
        StringBuilder sb = new StringBuilder(v.length * 9).append('[');
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(v[i]);
        }
        return sb.append(']').toString();
    }
}
