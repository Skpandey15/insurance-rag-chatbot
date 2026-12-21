package com.example.ragchat.guard;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns a token classifier's answer into character spans of people's names. Pure logic with no model in it, so it is tested on its own.
 *
 * <p>The model labels every token (BIO scheme: {@code B-PER} begins a name, {@code I-PER} continues it, {@code O} is anything else, and
 * the classes ORG, LOC and MISC are ignored here). A word split into several pieces is judged by its FIRST piece, the convention the
 * model was trained with, and a name found that way takes in all of its pieces. Consecutive name words form one span ("John Smith");
 * a new {@code B-PER} starts a new span.
 */
final class NameSpans {

    private NameSpans() {}

    /**
     * @param labels  one label per token, such as "B-PER" or "O"
     * @param wordIds the word each token belongs to, or a negative number for special tokens ([CLS], [SEP])
     * @param starts  where each token starts in the text; ends: where it ends (exclusive)
     */
    static List<NameTagger.Span> personSpans(String[] labels, long[] wordIds, int[] starts, int[] ends) {
        List<NameTagger.Span> out = new ArrayList<>();
        int start = -1;
        int end = -1;
        long previousWord = -1;
        boolean inName = false;          // the word being read is part of a name
        for (int i = 0; i < labels.length; i++) {
            if (wordIds[i] < 0 || ends[i] <= starts[i]) {
                continue;                // a special token, or a token with no text
            }
            boolean firstPieceOfWord = wordIds[i] != previousWord;
            previousWord = wordIds[i];
            if (firstPieceOfWord) {
                String label = labels[i];
                boolean begins = "B-PER".equals(label);
                boolean continues = "I-PER".equals(label);
                if (begins || (continues && start < 0)) {
                    if (start >= 0) {
                        out.add(new NameTagger.Span(start, end));
                    }
                    start = starts[i];
                    end = ends[i];
                    inName = true;
                } else if (continues) {
                    end = ends[i];
                    inName = true;
                } else {
                    if (start >= 0) {
                        out.add(new NameTagger.Span(start, end));
                    }
                    start = -1;
                    inName = false;
                }
            } else if (inName) {
                end = ends[i];           // a later piece of a word that is part of a name
            }
        }
        if (start >= 0) {
            out.add(new NameTagger.Span(start, end));
        }
        return out;
    }
}
