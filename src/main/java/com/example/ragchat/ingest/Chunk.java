package com.example.ragchat.ingest;

/**
 * A retrievable piece of a document.
 *
 * @param sectionPath heading trail, e.g. "Auto Insurance - California > Collision". It is embedded WITH the
 *                    text so the chunk carries its own context (design doc, section 5.1).
 * @param tokenCount  approximate (words x 1.3); only used for budgeting and stats
 */
public record Chunk(int ordinal, String sectionPath, String text, int tokenCount) {

    /** The text that gets embedded and keyword-indexed. */
    public String embeddingText() {
        return sectionPath + "\n" + text;
    }
}
