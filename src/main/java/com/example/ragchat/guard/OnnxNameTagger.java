package com.example.ragchat.guard;

import ai.djl.huggingface.tokenizers.Encoding;
import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.djl.huggingface.tokenizers.jni.CharSpan;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Recognises people's names with {@code Xenova/bert-base-NER} (an int8 ONNX export of dslim/bert-base-NER, MIT licence, about 109 MB),
 * in this process on ONNX Runtime, the same runtime that already serves the embedding model and the cross-encoder. No network at runtime.
 *
 * <p>Known limits, measured in {@code eval/ner-2026-12-21/}: the model is CASED (it leans on capital letters), so a text typed ALL in
 * lower case or ALL in capitals is first rewritten with a capital at the start of each word ({@link #restoreCase}) before the model
 * sees it; that recovers most names but also flags some ordinary words. The model was trained on English news text, not on insurance
 * questions or on names from every culture, and it sometimes mistakes a place, a company or an ordinary word for a name (which only
 * costs a little context: the text says [NAME]).
 *
 * <p>Cost is bounded: a text is cut into windows of about {@value #WINDOW_CHARS} characters at word boundaries, only the first
 * {@value #MAX_TOTAL_CHARS} characters are examined, and a window that would need more than {@value #MAX_TOKENS} tokens is examined up
 * to that many. Anything beyond is NOT checked for names (the pattern rules still apply to all of it).
 *
 * <p>It never throws from {@link #personSpans}: if the model fails on a text, that window is reported as having no names, a counter is
 * incremented and a warning is logged (at most one per 10 seconds). That keeps redaction at least as good as the pattern rules, at the price
 * that a failure lets a name through; it shows in {@code rag_redaction_names_failures_total}.
 */
public final class OnnxNameTagger implements NameTagger, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(OnnxNameTagger.class);

    static final int WINDOW_CHARS = 500;
    static final int MAX_TOTAL_CHARS = 5_000;
    static final int MAX_TOKENS = 512;                    // the model's position limit
    private static final long WARN_EVERY_NANOS = 10_000_000_000L;

    private final OrtEnvironment env;
    private final OrtSession session;
    private final HuggingFaceTokenizer tokenizer;
    private final Set<String> inputNames;
    private final String[] labels;
    private final Timer time;
    private final Counter failures;
    private final Counter found;
    private final Counter cutOff;
    private final boolean restoreCase;
    private final AtomicLong lastWarning = new AtomicLong(System.nanoTime() - WARN_EVERY_NANOS);

    /** Fails with IllegalStateException when the model cannot be loaded: whoever switched name redaction on must not run without it. */
    public OnnxNameTagger(String modelDir, int threads, MeterRegistry registry) {
        this(modelDir, threads, registry, true);
    }

    /** @param restoreCase false only to measure what the case rewrite adds (the evaluation does); production always uses true */
    OnnxNameTagger(String modelDir, int threads, MeterRegistry registry, boolean restoreCase) {
        this.restoreCase = restoreCase;
        Path dir = Path.of(modelDir);
        Path model = dir.resolve("model_quantized.onnx");
        Path tokenizerFile = dir.resolve("tokenizer.json");
        Path config = dir.resolve("config.json");
        for (Path p : List.of(model, tokenizerFile, config)) {
            if (!Files.isRegularFile(p)) {
                throw new IllegalStateException("app.redaction.names.enabled is true but " + p + " does not exist; run scripts/fetch-ner-model.sh");
            }
        }
        try {
            this.labels = readLabels(config);
            this.env = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions options = new OrtSession.SessionOptions();
            options.setIntraOpNumThreads(Math.max(1, threads));
            options.setInterOpNumThreads(1);
            this.session = env.createSession(model.toString(), options);
            this.inputNames = session.getInputNames();
            this.tokenizer = HuggingFaceTokenizer.builder().optTokenizerPath(tokenizerFile).optTruncation(true).optMaxLength(MAX_TOKENS)
                    .optPadding(false).build();
        } catch (IOException | OrtException | RuntimeException | LinkageError e) {
            throw new IllegalStateException("app.redaction.names.enabled is true but the model in " + modelDir + " could not be loaded: " + e, e);
        }
        MeterRegistry meters = registry != null ? registry : new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        this.time = Timer.builder("rag.redaction.names.time").description("Time to look for names in one text (all its windows)")
                .publishPercentileHistogram().minimumExpectedValue(Duration.ofMillis(1)).maximumExpectedValue(Duration.ofSeconds(10)).register(meters);
        this.failures = Counter.builder("rag.redaction.names.failures").description("Windows of text the name model failed on (names in them were NOT redacted)").register(meters);
        this.found = Counter.builder("rag.redaction.names.found").description("Names found and replaced").register(meters);
        this.cutOff = Counter.builder("rag.redaction.names.unexamined").description("Texts longer than the examined limit (the rest was not checked for names)").register(meters);
        log.info("Name redaction is ON (model {}, {} thread(s))", modelDir, Math.max(1, threads));
    }

    private static String[] readLabels(Path config) throws IOException {
        JsonNode id2label = JsonMapper.builder().build().readTree(Files.readString(config)).get("id2label");
        if (id2label == null || !id2label.isObject() || id2label.size() < 3) {
            throw new IOException("config.json has no id2label");
        }
        String[] out = new String[id2label.size()];
        for (var field : id2label.properties()) {
            int id = Integer.parseInt(field.getKey());
            if (id < 0 || id >= out.length) {
                throw new IOException("id2label has an id out of range: " + id);
            }
            out[id] = field.getValue().asString();
        }
        if (!List.of(out).contains("B-PER") || !List.of(out).contains("I-PER")) {
            throw new IOException("the model has no PER label");
        }
        return out;
    }

    @Override
    public List<Span> personSpans(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        long started = System.nanoTime();
        List<Span> out = new ArrayList<>();
        if (text.length() > MAX_TOTAL_CHARS) {
            cutOff.increment();
        }
        for (int[] window : windows(text)) {
            try {
                String piece = text.substring(window[0], window[1]);
                for (Span s : tag(restoreCase ? restoreCase(piece) : piece)) {
                    out.add(new Span(s.start() + window[0], s.end() + window[0]));
                }
            } catch (OrtException | RuntimeException | LinkageError e) {
                failures.increment();
                warn(e);
            }
        }
        found.increment(out.size());
        time.record(Duration.ofNanos(System.nanoTime() - started));
        return out;
    }

    /**
     * A text with letters of one case only (all lower or all upper) gets a capital at the start of each word and lower case elsewhere,
     * because that is what names look like to this model. Mixed-case text is returned as is. The result has EXACTLY the length of the
     * input (each UTF-16 unit maps to one unit), so the offsets the model reports are valid for the original text.
     */
    static String restoreCase(String text) {
        boolean upper = false;
        boolean lower = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            upper |= Character.isUpperCase(c) || Character.isTitleCase(c);
            lower |= Character.isLowerCase(c);
            if (upper && lower) {
                return text;
            }
        }
        if (!upper && !lower) {
            return text;
        }
        char[] out = text.toCharArray();
        boolean inWord = false;
        for (int i = 0; i < out.length; i++) {
            char c = out[i];
            if (Character.isLetter(c)) {
                out[i] = inWord ? Character.toLowerCase(c) : Character.toUpperCase(c);
                inWord = true;
            } else {
                inWord = Character.isDigit(c) || c == '\'' || c == '\u2019';       // digits and apostrophes stay inside a word
            }
        }
        return new String(out);
    }

    /** [start, end) pieces of at most WINDOW_CHARS characters, cut at whitespace where there is one, covering the first MAX_TOTAL_CHARS. */
    static List<int[]> windows(String text) {
        int limit = Math.min(text.length(), MAX_TOTAL_CHARS);
        List<int[]> out = new ArrayList<>();
        int start = 0;
        while (start < limit) {
            int end = Math.min(start + WINDOW_CHARS, limit);
            if (end < limit) {
                int cut = end;
                while (cut > start + WINDOW_CHARS / 2 && !Character.isWhitespace(text.charAt(cut - 1))) {
                    cut--;
                }
                if (cut > start + WINDOW_CHARS / 2) {
                    end = cut;
                }
            }
            out.add(new int[] {start, end});
            start = end;
        }
        return out;
    }

    private List<Span> tag(String window) throws OrtException {
        Encoding enc;
        synchronized (tokenizer) {     // the native tokenizer is cheap; serialising it keeps us clear of thread-safety questions
            enc = tokenizer.encode(window);
        }
        long[] ids = enc.getIds();
        int n = ids.length;
        if (enc.exceedMaxLength()) {
            cutOff.increment();
        }
        List<OnnxTensor> opened = new ArrayList<>();
        try {
            Map<String, OnnxTensor> inputs = new HashMap<>();
            inputs.put("input_ids", tensor(new long[][] {ids}, opened));
            inputs.put("attention_mask", tensor(new long[][] {enc.getAttentionMask()}, opened));
            inputs.put("token_type_ids", tensor(new long[][] {enc.getTypeIds()}, opened));
            inputs.keySet().removeIf(k -> !inputNames.contains(k));
            try (OrtSession.Result result = session.run(inputs)) {
                float[][][] logits = (float[][][]) result.get(0).getValue();     // [1, tokens, labels]
                String[] tokenLabels = new String[n];
                for (int i = 0; i < n; i++) {
                    float[] row = logits[0][i];
                    int best = 0;
                    for (int k = 1; k < row.length; k++) {
                        if (row[k] > row[best]) {
                            best = k;
                        }
                    }
                    tokenLabels[i] = best < labels.length ? labels[best] : "O";
                }
                CharSpan[] spans = enc.getCharTokenSpans();
                int[] starts = new int[n];
                int[] ends = new int[n];
                for (int i = 0; i < n; i++) {
                    starts[i] = spans[i] == null ? 0 : Math.max(0, Math.min(spans[i].getStart(), window.length()));
                    ends[i] = spans[i] == null ? 0 : Math.max(0, Math.min(spans[i].getEnd(), window.length()));
                }
                return NameSpans.personSpans(tokenLabels, enc.getWordIds(), starts, ends);
            }
        } finally {
            opened.forEach(OnnxTensor::close);
        }
    }

    private OnnxTensor tensor(long[][] data, List<OnnxTensor> opened) throws OrtException {
        OnnxTensor t = OnnxTensor.createTensor(env, data);
        opened.add(t);
        return t;
    }

    private void warn(Throwable e) {
        long now = System.nanoTime();
        long last = lastWarning.get();
        if (now - last >= WARN_EVERY_NANOS && lastWarning.compareAndSet(last, now)) {
            log.warn("The name model failed on a piece of text; names in it were not redacted (the pattern rules still were): {}", e.toString());
        }
    }

    @Override
    public void close() {
        try {
            session.close();
        } catch (OrtException e) {
            log.debug("closing the name model: {}", e.toString());
        }
        tokenizer.close();
    }
}
