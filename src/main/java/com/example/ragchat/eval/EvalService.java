package com.example.ragchat.eval;

import com.example.ragchat.chat.ChatService;
import com.example.ragchat.chat.QuestionScope;
import com.example.ragchat.chat.Decision;
import com.example.ragchat.config.AppProperties;
import com.example.ragchat.retrieval.RelevanceScorer;
import com.example.ragchat.retrieval.SemanticRelevance;
import com.example.ragchat.store.RetrievedChunk;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Offline evaluation against a "golden set" (design doc, section 8.1). It scores the part of the system that
 * decides most of the quality, retrieval plus the pre-LLM decision, WITHOUT calling the LLM, so it is free,
 * fast and deterministic. Run it after any change to chunking, embeddings, thresholds or guard rules.
 *
 * <p>golden.tsv columns: id, state, product, question, expect [, KNOWN_GAP]
 * <br>expect = comma-separated doc ids that should appear in the top-k, OR one of HANDOFF, QUOTE, INJECTION, NO_ANSWER.
 * <br>KNOWN_GAP marks a case we know fails today (an "expected failure"): it is reported but is not counted as a
 * regression. Remove the marker once it is fixed, so a future break is noticed.
 */
@Service
public class EvalService {

    public record EvalCase(
            String id, String question, String expected, String actual, boolean passed, boolean knownGap,
            int firstHitRank, List<String> retrievedDocs, double topSimilarity, double termCoverage,
            List<String> missingTerms, double relevanceScore, String reason) {}

    public record EvalReport(
            int total, int passed, int answerCases, int hitAtK, double mrr, int k,
            int unexpectedFailures, int knownGaps, List<EvalCase> cases) {

        public String toText() {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format("%-5s %-9s %-10s %-6s %-5s %-5s %-5s %-6s %s%n", "id", "expected", "actual", "result", "rank", "sim", "cov", "ce", "question"));
            for (EvalCase c : cases) {
                String exp = c.expected().length() > 9 ? c.expected().substring(0, 8) + "~" : c.expected();
                String result = c.passed() ? (c.knownGap() ? "FIXED" : "ok") : (c.knownGap() ? "xfail" : "FAIL");
                sb.append(String.format("%-5s %-9s %-10s %-6s %-5s %-5.2f %-5.2f %-6s %s%n", c.id(), exp, c.actual(), result,
                        c.firstHitRank() > 0 ? String.valueOf(c.firstHitRank()) : "-", c.topSimilarity(), c.termCoverage(),
                        Double.isNaN(c.relevanceScore()) ? "-" : String.format("%.1f", c.relevanceScore()),
                        c.question().length() > 60 ? c.question().substring(0, 60) + "..." : c.question()));
                if (!c.passed() && !c.missingTerms().isEmpty()) {
                    sb.append(String.format("%-5s %s%n", "", "   not found in passages: " + c.missingTerms()));
                }
            }
            sb.append(String.format("%nPassed             : %d/%d (%.0f%%)%n", passed, total, 100.0 * passed / Math.max(1, total)));
            sb.append(String.format("Retrieval hit@%d     : %d/%d (%.0f%%)   MRR %.3f%n", k, hitAtK, answerCases, 100.0 * hitAtK / Math.max(1, answerCases), mrr));
            sb.append(String.format("Unexpected failures: %d   (known gaps, tracked: %d)%n", unexpectedFailures, knownGaps));
            long fixed = cases.stream().filter(c -> c.passed() && c.knownGap()).count();
            if (fixed > 0) {
                sb.append(String.format("%d case(s) tagged KNOWN_GAP now pass (FIXED): remove their tag in the golden file.%n", fixed));
            }
            return sb.toString();
        }
    }

    /**
     * Diagnostic export for offline analysis: one row per case that reached retrieval, with its label and every
     * number a relevance rule could use. Used to choose and validate decision rules (see eval/analysis/analyze.py).
     */
    public String signalsTsv() throws IOException {
        return signalsTsv(Path.of(props.evalFile()));
    }

    public String signalsTsv(Path file) throws IOException {
        StringBuilder sb = new StringBuilder("id\tlabel\tlegacy\ttopSim\tcov\tterms\tmissing\trrfTop\t"
                + "sentMax\tsentMaxExp\twinMax\tctxMax\theadMax\tcorpusMax\tcorpusMean\tcorpusStd\t"
                + "ceChunk\tceCtx\tceTop1\tceSent\tceExp\tq\n");
        for (String line : Files.readAllLines(file)) {
            if (line.isBlank() || line.startsWith("#") || line.startsWith("id\t")) {
                continue;
            }
            String[] f = line.split("\t", -1);
            if (f.length < 5) {
                continue;
            }
            String state = f[1].trim().equals("-") ? null : f[1].trim();
            String product = f[2].trim().equals("-") ? null : f[2].trim();
            String question = f[3].trim();
            QuestionScope.Scope scope = QuestionScope.resolve(question, state, product); // same as a live chat
            ChatService.Plan plan = chat.plan(question, scope.state(), scope.product(), List.of());
            if (plan.retrieval().isEmpty()) {
                continue; // answered by a guard (handoff, quote, injection) before retrieval
            }
            SemanticRelevance.Signals s = relevance.analyze(
                    plan.safeQuestion(), plan.retrieval().expansion().augment(plan.safeQuestion()), plan.retrieval().chunks());
            double[] ce = crossEncoderSignals(plan);
            sb.append(String.format(java.util.Locale.ROOT,
                    "%s\t%s\t%s\t%.4f\t%.4f\t%d\t%d\t%.5f\t%.4f\t%.4f\t%.4f\t%.4f\t%.4f\t%.4f\t%.4f\t%.4f\t"
                            + "%.3f\t%.3f\t%.3f\t%.3f\t%.3f\t%s%n",
                    f[0].trim(), NON_ANSWER.contains(f[4].trim()) ? "DECLINE" : "ANSWER", plan.decision().name(),
                    plan.retrieval().topSimilarity(), plan.termCoverage(), plan.termCount(), plan.missingTerms().size(),
                    plan.retrieval().chunks().get(0).rrfScore(), s.sentMax(), s.sentMaxExp(), s.winMax(), s.ctxMax(),
                    s.headMax(), s.corpusMax(), s.corpusMean(), s.corpusStd(), ce[0], ce[1], ce[2], ce[3], ce[4], question));
        }
        return sb.toString();
    }

    /** Cross-encoder scores in several framings, so the analysis can pick the one that separates best. NaN if no model. */
    private double[] crossEncoderSignals(ChatService.Plan plan) {
        double[] nan = {Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN};
        if (!scorer.isAvailable()) {
            return nan;
        }
        String q = plan.safeQuestion();
        List<RetrievedChunk> chunks = plan.retrieval().chunks();
        List<String> plain = chunks.stream().map(RetrievedChunk::text).toList();
        List<String> withHeading = chunks.stream().map(c -> c.sectionPath() + ". " + c.text()).toList();
        List<String> sentences = new ArrayList<>();
        for (RetrievedChunk c : chunks) {
            String heading = c.sectionPath().contains(" > ")
                    ? c.sectionPath().substring(c.sectionPath().lastIndexOf(" > ") + 3) : c.sectionPath();
            for (String s : SemanticRelevance.sentences(c.text())) {
                sentences.add(heading + ". " + s);
            }
        }
        List<Double> ctx = scorer.score(q, withHeading);
        return new double[] {
            max(scorer.score(q, plain)),
            max(ctx),
            ctx.get(0),
            max(scorer.score(q, sentences)),
            max(scorer.score(plan.retrieval().expansion().augment(q), withHeading))
        };
    }

    private static double max(List<Double> v) {
        return v.stream().mapToDouble(Double::doubleValue).max().orElse(Double.NaN);
    }

    private static final Set<String> NON_ANSWER = Set.of("HANDOFF", "QUOTE", "INJECTION", "NO_ANSWER");

    private final AppProperties props;
    private final ChatService chat;
    private final SemanticRelevance relevance;
    private final RelevanceScorer scorer;

    public EvalService(AppProperties props, ChatService chat, SemanticRelevance relevance, RelevanceScorer scorer) {
        this.props = props;
        this.chat = chat;
        this.relevance = relevance;
        this.scorer = scorer;
    }

    public EvalReport run() throws IOException {
        return run(Path.of(props.evalFile()));
    }

    /** The frozen holdout set that sits next to the golden file. Run it deliberately, never while tuning. */
    public Path holdoutFile() {
        return Path.of(props.evalFile()).resolveSibling("holdout.tsv");
    }

    public EvalReport run(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file);
        List<EvalCase> cases = new ArrayList<>();
        int passedCount = 0;
        int unexpected = 0;
        int knownGaps = 0;
        int answerCases = 0;
        int hits = 0;
        double rrSum = 0;

        for (String line : lines) {
            if (line.isBlank() || line.startsWith("#") || line.startsWith("id\t")) {
                continue;
            }
            String[] f = line.split("\t", -1);
            if (f.length < 5) {
                continue;
            }
            String id = f[0].trim();
            String state = f[1].trim().equals("-") ? null : f[1].trim();
            String product = f[2].trim().equals("-") ? null : f[2].trim();
            String question = f[3].trim();
            String expect = f[4].trim();
            boolean knownGap = f.length > 5 && f[5].trim().equals("KNOWN_GAP");

            QuestionScope.Scope scope = QuestionScope.resolve(question, state, product); // same as a live chat
            ChatService.Plan plan = chat.plan(question, scope.state(), scope.product(), List.of());
            String actual = plan.decision().name();
            boolean expectAnswer = !NON_ANSWER.contains(expect);
            boolean decisionOk = actual.equals(expectAnswer ? Decision.ANSWER.name() : expect);

            List<String> retrievedDocs = plan.retrieval().chunks().stream().map(RetrievedChunk::docId).toList();
            int rank = 0;
            if (expectAnswer) {
                answerCases++;
                Set<String> wanted = Set.of(expect.split("\\s*,\\s*"));
                for (int i = 0; i < retrievedDocs.size(); i++) {
                    if (wanted.contains(retrievedDocs.get(i))) {
                        rank = i + 1;
                        break;
                    }
                }
                if (rank > 0) {
                    hits++;
                    rrSum += 1.0 / rank;
                }
            }

            boolean passed = decisionOk && (!expectAnswer || rank > 0);
            if (passed) {
                passedCount++;
            } else if (knownGap) {
                knownGaps++;
            } else {
                unexpected++;
            }
            cases.add(new EvalCase(id, question, expect, actual, passed, knownGap, rank, retrievedDocs,
                    plan.retrieval().topSimilarity(), plan.termCoverage(), plan.missingTerms(), plan.relevanceScore(), plan.reason()));
        }
        return new EvalReport(cases.size(), passedCount, answerCases, hits,
                answerCases == 0 ? 0 : rrSum / answerCases, props.retrieval().topK(), unexpected, knownGaps, cases);
    }
}
