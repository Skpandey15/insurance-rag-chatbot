package com.example.ragchat.ingest;

import java.time.LocalDate;

/** One source document after front-matter parsing. {@code contentHash} drives change detection. */
public record ParsedDocument(
        String docId,
        String title,
        String product,
        String state,
        String docType,
        String version,
        LocalDate effectiveDate,
        String sourcePath,
        String contentHash,
        String body) {}
