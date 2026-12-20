package com.example.ragchat.ingest;

import com.example.ragchat.config.AppProperties;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Section-aware chunker (design doc, section 5.1).
 *
 * <ul>
 *   <li>Splits on markdown headings and records the heading trail as the chunk's {@code sectionPath}.
 *   <li>Packs paragraphs (or sentences, for very long paragraphs) up to {@code targetWords}.
 *   <li>Carries {@code overlapWords} from the end of one chunk to the start of the next, within a section only.
 * </ul>
 *
 * Chunk size is bounded by the embedding model's input limit (MiniLM truncates at ~256 tokens).
 */
@Component
public class Chunker {

    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.*)$");
    private static final Pattern SENTENCE_SPLIT = Pattern.compile("(?<=[.!?])\\s+");
    private static final Pattern PARAGRAPH_SPLIT = Pattern.compile("\\n\\s*\\n");

    private final int targetWords;
    private final int overlapWords;

    @Autowired
    public Chunker(AppProperties props) {
        this(props.chunking().targetWords(), props.chunking().overlapWords());
    }

    public Chunker(int targetWords, int overlapWords) {
        if (targetWords <= overlapWords) {
            throw new IllegalArgumentException("targetWords must be larger than overlapWords");
        }
        this.targetWords = targetWords;
        this.overlapWords = overlapWords;
    }

    public List<Chunk> chunk(String markdown, String docTitle) {
        List<Chunk> out = new ArrayList<>();
        String[] trail = new String[7]; // index = heading level (1..6)
        StringBuilder section = new StringBuilder();
        String path = docTitle;

        for (String line : markdown.split("\n", -1)) {
            Matcher m = HEADING.matcher(line);
            if (m.matches()) {
                flush(section, path, out);
                int level = m.group(1).length();
                trail[level] = m.group(2).trim();
                for (int i = level + 1; i < trail.length; i++) {
                    trail[i] = null;
                }
                path = pathOf(trail, docTitle);
            } else {
                section.append(line).append('\n');
            }
        }
        flush(section, path, out);

        List<Chunk> numbered = new ArrayList<>(out.size());
        for (int i = 0; i < out.size(); i++) {
            Chunk c = out.get(i);
            numbered.add(new Chunk(i, c.sectionPath(), c.text(), c.tokenCount()));
        }
        return numbered;
    }

    private static String pathOf(String[] trail, String fallback) {
        List<String> parts = new ArrayList<>();
        for (String t : trail) {
            if (t != null && !t.isBlank()) {
                parts.add(t);
            }
        }
        return parts.isEmpty() ? fallback : String.join(" > ", parts);
    }

    private record Unit(String text, boolean startsParagraph) {}

    private void flush(StringBuilder section, String path, List<Chunk> out) {
        String text = section.toString().strip();
        section.setLength(0);
        if (text.isEmpty()) {
            return;
        }
        List<Unit> units = new ArrayList<>();
        for (String paragraph : PARAGRAPH_SPLIT.split(text)) {
            String p = paragraph.strip();
            if (p.isEmpty()) {
                continue;
            }
            if (words(p) <= targetWords) {
                units.add(new Unit(p, true));
            } else {
                boolean first = true;
                for (String sentence : SENTENCE_SPLIT.split(p)) {
                    units.add(new Unit(sentence, first));
                    first = false;
                }
            }
        }

        StringBuilder cur = new StringBuilder();
        int curWords = 0;
        boolean hasContent = false; // false while cur holds only carried-over overlap
        for (Unit u : units) {
            int w = words(u.text());
            if (hasContent && curWords + w > targetWords) {
                String emitted = cur.toString().strip();
                out.add(new Chunk(0, path, emitted, approxTokens(words(emitted))));
                String tail = tail(emitted, overlapWords);
                cur.setLength(0);
                cur.append(tail);
                curWords = words(tail);
                hasContent = false;
            }
            if (!cur.isEmpty()) {
                cur.append(u.startsParagraph() ? "\n" : " ");
            }
            cur.append(u.text());
            curWords += w;
            hasContent = true;
        }
        if (hasContent) {
            String emitted = cur.toString().strip();
            out.add(new Chunk(0, path, emitted, approxTokens(words(emitted))));
        }
    }

    private static String tail(String text, int n) {
        String[] w = text.split("\\s+");
        if (w.length <= n) {
            return text;
        }
        return String.join(" ", Arrays.copyOfRange(w, w.length - n, w.length));
    }

    static int words(String s) {
        String t = s.strip();
        return t.isEmpty() ? 0 : t.split("\\s+").length;
    }

    private static int approxTokens(int words) {
        return (int) Math.ceil(words * 1.3);
    }
}
