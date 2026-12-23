package com.example.ragchat.testdb;

import com.example.ragchat.embed.Embedder;
import com.example.ragchat.ingest.Chunk;
import com.example.ragchat.ingest.ParsedDocument;
import java.util.List;
import java.util.Random;

/** Small data for the database tests: documents, chunks and vectors of the size the table expects. */
public final class Fixtures {

    private Fixtures() {}

    /** Deterministic vectors: the same text always gets the same one. No model is loaded. */
    public static final Embedder EMBEDDER = new Embedder() {
        @Override
        public float[] embed(String text) {
            Random random = new Random(text.hashCode());
            float[] v = new float[dimension()];
            for (int i = 0; i < v.length; i++) {
                v[i] = random.nextFloat() - 0.5f;
            }
            return v;
        }

        @Override
        public int dimension() {
            return 384;
        }

        @Override
        public String modelName() {
            return "test";
        }
    };

    public static ParsedDocument document(String id, String product, String state, String body) {
        return new ParsedDocument(id, id, product, state, "product_guide", "1", null, id + ".md",
                Integer.toHexString(body.hashCode()), body);
    }

    public static List<Chunk> oneChunk(String text) {
        return List.of(new Chunk(0, "Section", text, text.split(" ").length));
    }

    public static List<float[]> vectorsFor(List<Chunk> chunks) {
        return chunks.stream().map(c -> EMBEDDER.embed(c.embeddingText())).toList();
    }
}
