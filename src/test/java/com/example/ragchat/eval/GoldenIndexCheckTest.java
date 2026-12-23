package com.example.ragchat.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.ragchat.ingest.IndexCheck;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

class GoldenIndexCheckTest {

    private static EvalService.EvalCase one(String id, boolean passed, boolean knownGap) {
        return new EvalService.EvalCase(id, "q", "auto-ca", "NO_ANSWER", passed, knownGap, 0, List.of(), 0, 0, List.of(), 0, "");
    }

    private static IndexCheck.Verdict verdict(EvalService.EvalReport report, IOException failure) {
        return new GoldenIndexCheck(new EvalService(null, null, null, null) {
            @Override
            public EvalReport run() throws IOException {
                if (failure != null) {
                    throw failure;
                }
                return report;
            }
        }).check();
    }

    private static EvalService.EvalReport report(int unexpected, EvalService.EvalCase... cases) {
        return new EvalService.EvalReport(cases.length, 0, 0, 0, 0, 5, unexpected, 0, List.of(cases));
    }

    @Test
    void passesWithKnownGapsAndNoUnexpectedFailure() {
        assertThat(verdict(report(0, one("a", true, false), one("b", false, true)), null).passed()).isTrue();
    }

    @Test
    void refusesOneUnexpectedFailureAndNamesIt() {
        IndexCheck.Verdict v = verdict(report(1, one("a", true, false), one("lost", false, false), one("gap", false, true)), null);

        assertThat(v.passed()).isFalse();
        assertThat(v.summary()).contains("lost", "expected auto-ca").doesNotContain("gap (");
    }

    @Test
    void refusesWhenThereIsNothingToAsk() {
        assertThat(verdict(report(0), null).passed()).isFalse();
        assertThat(verdict(null, new IOException("gone")).passed()).isFalse();
    }
}
