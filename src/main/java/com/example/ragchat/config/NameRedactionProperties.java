package com.example.ragchat.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Redaction of people's names with a small neural model (see {@code OnnxNameTagger}). OFF by default: the model is a 109 MB download
 * (scripts/fetch-ner-model.sh) and every redacted text costs CPU, which has to be measured on the target before it is switched on
 * (eval/ner-2026-12-21/).
 *
 * @param enabled  true = names are replaced by [NAME]. If it is true and the model cannot be loaded the start FAILS: an operator who asked
 *                 for name redaction must not run without it unnoticed
 * @param modelDir folder with model_quantized.onnx, tokenizer.json and config.json
 * @param threads  ONNX Runtime threads used for one text; a request is short, so 1 or 2 is right and more only competes with other requests
 */
@ConfigurationProperties(prefix = "app.redaction.names")
public record NameRedactionProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("models/xenova-bert-base-ner") String modelDir,
        @DefaultValue("1") int threads) {}
