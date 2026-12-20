package com.example.ragchat.embed;

import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import org.springframework.stereotype.Component;

/** all-MiniLM-L6-v2 running in-process (ONNX). 384 dimensions, no network or API key needed. */
@Component
public class MiniLmEmbedder implements Embedder {

    private final AllMiniLmL6V2EmbeddingModel model = new AllMiniLmL6V2EmbeddingModel();

    @Override
    public float[] embed(String text) {
        return model.embed(text).content().vector();
    }

    @Override
    public int dimension() {
        return 384;
    }

    @Override
    public String modelName() {
        return "all-MiniLM-L6-v2";
    }
}
