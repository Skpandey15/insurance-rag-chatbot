package com.example.ragchat.web;

import com.example.ragchat.chat.ChatService;
import com.example.ragchat.eval.EvalService;
import com.example.ragchat.ingest.IngestionService;
import com.example.ragchat.store.ChunkRepository;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operator endpoints. No authentication in the MVP, so the server binds to 127.0.0.1 only (see application.yml).
 * Before exposing this anywhere, put it behind real auth.
 */
@RestController
@RequestMapping("/v1/admin")
public class AdminController {

    private final IngestionService ingestion;
    private final ChunkRepository chunks;
    private final EvalService eval;
    private final ChatService chat;

    public AdminController(IngestionService ingestion, ChunkRepository chunks, EvalService eval, ChatService chat) {
        this.ingestion = ingestion;
        this.chunks = chunks;
        this.eval = eval;
        this.chat = chat;
    }

    @PostMapping("/reindex")
    public IngestionService.IngestReport reindex(@RequestParam(defaultValue = "false") boolean force) {
        return ingestion.ingest(force);
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Object> out = new LinkedHashMap<>(chunks.stats());
        out.put("llm", chat.llmName());
        return out;
    }

    @GetMapping(value = "/eval", produces = MediaType.APPLICATION_JSON_VALUE)
    public EvalService.EvalReport evalJson() throws IOException {
        return eval.run();
    }

    /** The frozen holdout (eval/holdout.tsv). Deliberately separate from /eval so it is never run by accident. */
    @GetMapping(value = "/eval/holdout.txt", produces = MediaType.TEXT_PLAIN_VALUE)
    public String holdoutText() throws IOException {
        return eval.run(eval.holdoutFile()).toText();
    }

    @GetMapping(value = "/eval/holdout/signals.tsv", produces = MediaType.TEXT_PLAIN_VALUE)
    public String holdoutSignals() throws IOException {
        return eval.signalsTsv(eval.holdoutFile());
    }

    @GetMapping(value = "/eval/signals.tsv", produces = MediaType.TEXT_PLAIN_VALUE)
    public String evalSignals() throws IOException {
        return eval.signalsTsv();
    }

    @GetMapping(value = "/eval.txt", produces = MediaType.TEXT_PLAIN_VALUE)
    public String evalText() throws IOException {
        return eval.run().toText();
    }
}
