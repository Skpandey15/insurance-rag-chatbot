package com.example.ragchat.web;

import com.example.ragchat.chat.ChatService;
import com.example.ragchat.auth.JwtVerifier;
import com.example.ragchat.chat.SessionStore;
import com.example.ragchat.config.AuthProperties;
import com.example.ragchat.eval.EvalService;
import com.example.ragchat.ingest.IngestionService;
import com.example.ragchat.ops.ServiceMode;
import com.example.ragchat.ops.ServiceModeSwitch;
import com.example.ragchat.store.ChunkRepository;
import com.example.ragchat.store.RetentionJob;
import com.example.ragchat.store.RetentionService;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operator endpoints, guarded by {@link AdminAccess}. They are not routed from outside the cluster.
 */
@RestController
@RequestMapping("/v1/admin")
public class AdminController {

    private final IngestionService ingestion;
    private final ChunkRepository chunks;
    private final EvalService eval;
    private final ChatService chat;
    private final RetentionJob retentionJob;
    private final RetentionService retention;
    private final SessionStore sessions;
    private final AuthProperties auth;
    private final ChatAdmission admission;
    private final DataSource dataSource;
    private final ServiceModeSwitch serviceMode;

    public AdminController(IngestionService ingestion, ChunkRepository chunks, EvalService eval, ChatService chat,
                           RetentionJob retentionJob, RetentionService retention, SessionStore sessions, AuthProperties auth,
                           ChatAdmission admission, DataSource dataSource, ServiceModeSwitch serviceMode) {
        this.serviceMode = serviceMode;
        this.auth = auth;
        this.admission = admission;
        this.dataSource = dataSource;
        this.ingestion = ingestion;
        this.chunks = chunks;
        this.eval = eval;
        this.chat = chat;
        this.retentionJob = retentionJob;
        this.retention = retention;
        this.sessions = sessions;
    }

    public record ModeRequest(String mode) {}

    /** The kill switch: which parts of the service are on (see {@link ServiceMode}). */
    @GetMapping("/mode")
    public Map<String, Object> mode() {
        return Map.of("mode", serviceMode.current().name().toLowerCase(Locale.ROOT));
    }

    /** Sets it for every instance; the others follow within a few seconds. */
    @PutMapping("/mode")
    public Map<String, Object> setMode(@RequestBody ModeRequest request) {
        ServiceMode next = ServiceMode.parse(request == null ? null : request.mode());
        serviceMode.set(next);
        AdminAccess.detail("mode " + next);
        return mode();
    }

    /** Runs the retention purge now instead of waiting for the schedule. */
    @PostMapping("/retention/run")
    public Map<String, Object> runRetention() {
        Map<String, Object> out = new LinkedHashMap<>();
        var report = retentionJob.runNow();
        out.put("ran", report.isPresent());
        report.ifPresent(r -> {
            out.put("messagesDeleted", r.messages());
            out.put("feedbackDeleted", r.feedback());
            out.put("conversationsDeleted", r.conversations());
        });
        return out;
    }

    /** Erases everything stored about one conversation (a customer's deletion request), including its live session. */
    @DeleteMapping("/conversations/{id}")
    public Map<String, Object> eraseConversation(@PathVariable String id) {
        String convId = ChatService.resolveConversationId(id);
        sessions.remove(convId);
        var r = retention.eraseConversation(convId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("conversationId", convId);
        out.put("messagesDeleted", r.messages());
        out.put("feedbackDeleted", r.feedback());
        out.put("conversationsDeleted", r.conversations());
        return out;
    }

    public record EraseCallerRequest(String sub, String iss) {}

    /**
     * Erases everything stored about one signed-in caller (a "delete my data" request): all their conversations, messages,
     * feedback and live sessions. The caller is named in the BODY, not the URL, because a subject can be an email address.
     * {@code iss} defaults to the configured issuer. Conversations opened while authentication was off have no owner and are
     * not found; erase those by id.
     */
    @PostMapping("/owners/erase")
    public Map<String, Object> eraseCaller(@RequestBody EraseCallerRequest req) {
        if (!auth.jwtEnabled()) {
            throw new IllegalArgumentException("authentication is off (app.auth.mode), so no conversation has an owner");
        }
        if (req == null || req.sub() == null || req.sub().isBlank()) {
            throw new IllegalArgumentException("sub is required");
        }
        String iss = req.iss() != null ? req.iss() : auth.jwt().issuer();
        String owner = JwtVerifier.ownerOf(iss == null ? "" : iss.strip(), req.sub());
        AdminAccess.detail("owner " + owner);   // the hashed id, as stored; never the sign-in name
        int liveSessions = sessions.removeByOwner(owner);
        var r = retention.eraseOwner(owner);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sessionsDeleted", liveSessions);
        out.put("conversationsDeleted", r.conversations());
        out.put("messagesDeleted", r.messages());
        out.put("feedbackDeleted", r.feedback());
        return out;
    }

    @PostMapping("/reindex")
    public IngestionService.IngestReport reindex(@RequestParam(defaultValue = "false") boolean force) {
        IngestionService.IngestReport report = ingestion.ingest(force);
        AdminAccess.detail("force=" + force + (report.rejected() == null ? "" : ", rejected"));
        return report;
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Object> out = new LinkedHashMap<>(chunks.stats());
        out.put("llm", chat.llmName());
        out.put("mode", serviceMode.current().name().toLowerCase(Locale.ROOT));
        out.put("admission", admission.snapshot());
        out.put("dbPool", poolSnapshot(dataSource));
        out.put("turnsNotStored", chat.turnsNotStored());
        return out;
    }

    /** The connection pool right now: used to check that the pool is big enough for the admission limit (see application.yml). */
    static Map<String, Object> poolSnapshot(DataSource ds) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (ds instanceof HikariDataSource h) {
            out.put("maximumPoolSize", h.getMaximumPoolSize());
            HikariPoolMXBean pool = h.getHikariPoolMXBean();   // null until the pool has started
            if (pool != null) {
                out.put("active", pool.getActiveConnections());
                out.put("idle", pool.getIdleConnections());
                out.put("waitingForAConnection", pool.getThreadsAwaitingConnection());
            }
        }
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
