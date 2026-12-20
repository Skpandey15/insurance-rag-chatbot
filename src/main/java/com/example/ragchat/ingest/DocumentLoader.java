package com.example.ragchat.ingest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/**
 * Reads markdown documents with a small front-matter block:
 *
 * <pre>
 * ---
 * title: Auto Insurance - California
 * product: auto
 * state: CA
 * doc_type: product_guide
 * version: 1
 * effective_date: 2026-01-01
 * ---
 * </pre>
 *
 * The doc id is the file name without extension.
 */
@Component
public class DocumentLoader {

    public List<ParsedDocument> loadAll(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            throw new IOException("Documents directory not found: " + dir.toAbsolutePath());
        }
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(p -> p.getFileName().toString().endsWith(".md"))
                    .sorted()
                    .map(this::parse)
                    .toList();
        }
    }

    ParsedDocument parse(Path path) {
        try {
            String raw = Files.readString(path, StandardCharsets.UTF_8);
            Map<String, String> meta = new HashMap<>();
            String body = raw;
            if (raw.startsWith("---")) {
                int end = raw.indexOf("\n---", 3);
                if (end > 0) {
                    for (String line : raw.substring(3, end).split("\n")) {
                        int colon = line.indexOf(':');
                        if (colon > 0) {
                            meta.put(line.substring(0, colon).trim().toLowerCase(), line.substring(colon + 1).trim());
                        }
                    }
                    body = raw.substring(end + 4);
                }
            }
            String fileName = path.getFileName().toString();
            String docId = fileName.substring(0, fileName.length() - ".md".length());
            String date = meta.get("effective_date");
            return new ParsedDocument(
                    docId,
                    meta.getOrDefault("title", docId),
                    meta.getOrDefault("product", "all").toLowerCase(),
                    meta.getOrDefault("state", "ALL").toUpperCase(),
                    meta.getOrDefault("doc_type", "product_guide"),
                    meta.getOrDefault("version", "1"),
                    date == null || date.isBlank() ? null : LocalDate.parse(date),
                    path.toString(),
                    sha256(raw),
                    body);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read " + path, e);
        }
    }

    static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
