package com.example.ragchat.guard;

import java.util.List;

/** Finds the people's names in a text. Used by {@link PiiRedactor} after the pattern rules, behind a switch. */
public interface NameTagger {

    /** A name occupies {@code text.substring(start, end)}. */
    record Span(int start, int end) {}

    /** The offsets are into the exact string passed in. Must not throw: on a problem return what was found (possibly nothing). */
    List<Span> personSpans(String text);

    /** The default: no name recognition (names are NOT redacted). */
    NameTagger NONE = text -> List.of();
}
