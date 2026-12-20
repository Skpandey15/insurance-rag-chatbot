package com.example.ragchat.embed;

/**
 * Turns text into a vector. Kept behind an interface so the model can be swapped (hosted API, bigger model).
 *
 * <p>Lock-in warning (design doc, section 5.1): vectors from different models are NOT comparable. Changing the
 * model means re-embedding every chunk, so record {@link #modelName()} with the index.
 */
public interface Embedder {
    float[] embed(String text);

    int dimension();

    String modelName();
}
