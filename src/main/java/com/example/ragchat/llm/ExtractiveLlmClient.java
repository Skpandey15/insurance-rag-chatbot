package com.example.ragchat.llm;

import com.example.ragchat.store.RetrievedChunk;
import java.util.List;
import java.util.function.Consumer;

/**
 * "Search mode": no model at all. It shows the top retrieved passages with citations.
 *
 * <p>This is the graceful-degradation path from the design (section 6.2): if the LLM is down, slow, or not
 * configured, the customer still gets the relevant official text instead of an error page.
 */
public class ExtractiveLlmClient implements LlmClient {

    private static final int MAX_PASSAGES = 3;
    private static final int MAX_WORDS_PER_PASSAGE = 110;

    @Override
    public LlmResult generate(LlmRequest request, Consumer<String> onToken) {
        List<RetrievedChunk> sources = request.sources();
        StringBuilder sb = new StringBuilder(
                "I'm in search mode right now, so I can't write a custom answer, and these passages may not answer your question. "
                        + "Here are the most relevant passages from our documents:\n\n");
        int n = Math.min(MAX_PASSAGES, sources.size());
        for (int i = 0; i < n; i++) {
            RetrievedChunk c = sources.get(i);
            sb.append('[').append(i + 1).append("] ").append(c.sectionPath()).append('\n')
                    .append(trimWords(c.text(), MAX_WORDS_PER_PASSAGE)).append("\n\n");
        }
        String text = sb.toString().strip();
        onToken.accept(text);
        return new LlmResult(text, "search-mode", 0, 0, true, false);
    }

    @Override
    public String name() {
        return "search-mode (no LLM)";
    }

    private static String trimWords(String text, int maxWords) {
        String[] words = text.split("\\s+");
        if (words.length <= maxWords) {
            return text;
        }
        return String.join(" ", java.util.Arrays.copyOf(words, maxWords)) + " ...";
    }
}
