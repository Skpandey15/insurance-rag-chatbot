package com.example.ragchat.eval;

import com.example.ragchat.ingest.IndexCheck;
import java.io.IOException;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * The golden questions as the check on a document update: the same rule as the merge gate (no unexpected failure), asked of
 * the live database with the new documents in it. It looks at the decision and at WHICH document is found, not at the facts in
 * the text: a wrong amount in a document passes it.
 */
@Component
public class GoldenIndexCheck implements IndexCheck {

    private static final int NAMED = 5;

    private final EvalService eval;

    public GoldenIndexCheck(EvalService eval) {
        this.eval = eval;
    }

    @Override
    public Verdict check() {
        EvalService.EvalReport report;
        try {
            report = eval.run();
        } catch (IOException e) {
            return new Verdict(false, "cannot read the golden questions: " + e);
        }
        if (report.total() == 0) {
            return new Verdict(false, "the golden question file has no questions");
        }
        if (report.unexpectedFailures() == 0) {
            return new Verdict(true, report.passed() + " of " + report.total() + " golden questions passed, no unexpected failure");
        }
        String failed = report.cases().stream()
                .filter(c -> !c.passed() && !c.knownGap())
                .limit(NAMED)
                .map(c -> c.id() + " (expected " + c.expected() + ", got " + c.actual() + " from " + c.retrievedDocs() + ")")
                .collect(Collectors.joining("; "));
        return new Verdict(false, report.unexpectedFailures() + " of " + report.total() + " golden questions failed: " + failed);
    }
}
