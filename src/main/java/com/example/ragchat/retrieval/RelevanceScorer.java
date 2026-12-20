package com.example.ragchat.retrieval;

import java.util.List;

/**
 * Reads a question TOGETHER with a passage and says how well the passage answers it.
 *
 * <p>This is what an embedding model cannot do. An embedding model turns the question and the passage into vectors
 * separately and compares their direction, which measures topic closeness ("how do I fix a leaking pipe" is close
 * to a water-damage passage). A cross-encoder lets every question word attend to every passage word, so it can tell
 * that a passage which MENTIONS the topic does not ANSWER the question.
 *
 * <p>Kept behind an interface so the model can be swapped (a bigger cross-encoder, or an LLM judge).
 */
public interface RelevanceScorer {

    /** False when no model is configured or it could not be loaded; callers must then skip this check. */
    boolean isAvailable();

    /**
     * One raw score (logit) per passage, in order. Higher = the passage answers the question better. The scale is
     * model-specific: only compare scores from the same model.
     */
    List<Double> score(String question, List<String> passages);

    String modelName();
}
