package com.example.ragchat.retrieval;

import ai.djl.huggingface.tokenizers.Encoding;
import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.example.ragchat.config.AppProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * A MS MARCO cross-encoder (MiniLM-L6, int8-quantised ONNX, about 23 MB) running in-process on ONNX Runtime, the same
 * runtime that already serves the embedding model. No network and no API key at runtime.
 *
 * <p>The model directory must hold {@code model_quantized.onnx} and {@code tokenizer.json}
 * ({@code app.relevance.model-dir}). If it is not configured or cannot be loaded the scorer reports itself
 * unavailable and the chatbot keeps using the key-word gate: a missing model file must never take the service down.
 */
@Component
public class OnnxCrossEncoder implements RelevanceScorer {

    private static final Logger log = LoggerFactory.getLogger(OnnxCrossEncoder.class);
    private static final String MODEL_FILE = "model_quantized.onnx";
    private static final String TOKENIZER_FILE = "tokenizer.json";
    private static final int MAX_TOKENS = 512; // the model's position limit; longer pairs are truncated

    private final String modelDir;
    private OrtEnvironment env;
    private OrtSession session;
    private HuggingFaceTokenizer tokenizer;
    private Set<String> inputNames = Set.of();

    @Autowired
    public OnnxCrossEncoder(AppProperties props) {
        this(props.relevance() == null ? "" : props.relevance().modelDir());
    }

    OnnxCrossEncoder(String modelDir) {
        this.modelDir = modelDir == null ? "" : modelDir.strip();
        load();
    }

    private void load() {
        if (modelDir.isEmpty()) {
            log.info("Cross-encoder disabled (app.relevance.model-dir is empty); using the key-word gate only");
            return;
        }
        Path model = Path.of(modelDir, MODEL_FILE);
        Path tok = Path.of(modelDir, TOKENIZER_FILE);
        if (!Files.isRegularFile(model) || !Files.isRegularFile(tok)) {
            log.warn("Cross-encoder files not found in {} (need {} and {}); using the key-word gate only",
                    modelDir, MODEL_FILE, TOKENIZER_FILE);
            return;
        }
        try {
            env = OrtEnvironment.getEnvironment();
            session = env.createSession(model.toString(), new OrtSession.SessionOptions());
            inputNames = session.getInputNames();
            tokenizer = HuggingFaceTokenizer.builder()
                    .optTokenizerPath(tok)
                    .optTruncation(true)
                    .optMaxLength(MAX_TOKENS)
                    .optPadding(false) // we pad per batch ourselves
                    .build();
            log.info("Cross-encoder loaded from {} (inputs {})", modelDir, inputNames);
        } catch (Exception | LinkageError e) {
            log.warn("Could not load the cross-encoder from {}: {}; using the key-word gate only", modelDir, e.toString());
            session = null;
            tokenizer = null;
        }
    }

    @Override
    public boolean isAvailable() {
        return session != null && tokenizer != null;
    }

    @Override
    public String modelName() {
        return "ms-marco-MiniLM-L-6-v2 (int8 ONNX)";
    }

    @Override
    public List<Double> score(String question, List<String> passages) {
        if (!isAvailable() || passages.isEmpty()) {
            return List.of();
        }
        int n = passages.size();
        Encoding[] enc = new Encoding[n];
        synchronized (tokenizer) { // the native tokenizer is cheap; serialising it keeps us clear of thread-safety questions
            for (int i = 0; i < n; i++) {
                enc[i] = tokenizer.encode(question, passages.get(i));
            }
        }
        int width = 0;
        for (Encoding e : enc) {
            width = Math.max(width, e.getIds().length);
        }
        long[][] ids = new long[n][width]; // zero padding: [PAD] is token 0 for BERT vocabularies
        long[][] mask = new long[n][width];
        long[][] types = new long[n][width];
        for (int i = 0; i < n; i++) {
            long[] a = enc[i].getIds();
            long[] m = enc[i].getAttentionMask();
            long[] t = enc[i].getTypeIds();
            System.arraycopy(a, 0, ids[i], 0, a.length);
            System.arraycopy(m, 0, mask[i], 0, m.length);
            System.arraycopy(t, 0, types[i], 0, t.length);
        }

        List<OnnxTensor> opened = new ArrayList<>();
        try {
            Map<String, OnnxTensor> inputs = new HashMap<>();
            inputs.put("input_ids", tensor(ids, opened));
            inputs.put("attention_mask", tensor(mask, opened));
            if (inputNames.contains("token_type_ids")) {
                inputs.put("token_type_ids", tensor(types, opened));
            }
            inputs.keySet().removeIf(k -> !inputNames.contains(k));
            try (OrtSession.Result result = session.run(inputs)) {
                float[][] logits = (float[][]) result.get(0).getValue(); // [batch, 1]
                List<Double> out = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    out.add((double) logits[i][0]);
                }
                return out;
            }
        } catch (OrtException e) {
            throw new IllegalStateException("Cross-encoder inference failed", e);
        } finally {
            opened.forEach(OnnxTensor::close);
        }
    }

    private OnnxTensor tensor(long[][] data, List<OnnxTensor> opened) throws OrtException {
        OnnxTensor t = OnnxTensor.createTensor(env, data);
        opened.add(t);
        return t;
    }
}
