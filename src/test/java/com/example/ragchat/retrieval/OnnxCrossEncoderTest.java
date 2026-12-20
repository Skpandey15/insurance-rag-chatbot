package com.example.ragchat.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Runs only when the model files are present (they are downloaded separately, see README). */
class OnnxCrossEncoderTest {

    private static final String DIR = "models/xenova-ms-marco-minilm-l6-v2";

    @Test
    void withoutModelFilesItReportsUnavailableInsteadOfFailing() {
        OnnxCrossEncoder none = new OnnxCrossEncoder("");
        assertThat(none.isAvailable()).isFalse();
        assertThat(none.score("q", List.of("p"))).isEmpty();
        assertThat(new OnnxCrossEncoder("/no/such/dir").isAvailable()).isFalse();
    }

    @Test
    void anAnsweringPassageOutscoresAPassageThatOnlySharesTheTopic() {
        assumeTrue(Files.isRegularFile(Path.of(DIR, "model_quantized.onnx")), "model files not downloaded");
        OnnxCrossEncoder ce = new OnnxCrossEncoder(DIR);
        assertThat(ce.isAvailable()).isTrue();

        String q = "What deductible options do I have for collision coverage?";
        List<Double> s = ce.score(q, List.of(
                "In California you can choose a collision deductible of $250, $500 or $1,000. A lower deductible means a higher premium.",
                "Optional roadside assistance covers towing up to 15 miles, battery jump-starts and lockout service.",
                "The best pizza place in Chicago is on the north side."));
        assertThat(s).hasSize(3);
        assertThat(s.get(0)).isGreaterThan(s.get(1)).isGreaterThan(s.get(2));
    }

    @Test
    void scoresBarelyDependOnWhatElseIsInTheBatch() {
        assumeTrue(Files.isRegularFile(Path.of(DIR, "model_quantized.onnx")), "model files not downloaded");
        OnnxCrossEncoder ce = new OnnxCrossEncoder(DIR);
        String q = "Is earthquake damage covered?";
        String short1 = "Earthquake damage is excluded from the standard policy.";
        String long1 = "Flood damage from rising water is excluded. Flood coverage must be purchased as a separate flood policy. "
                + "Sudden and accidental water damage, such as a burst pipe, is covered. Damage from gradual leaks is not covered.";
        double alone = ce.score(q, List.of(short1)).get(0);
        double batched = ce.score(q, List.of(long1, short1)).get(1); // padded to the longer neighbour
        // Padding is masked, but the int8 model quantises activations per batch tensor, so a neighbour can nudge a
        // score by under 1% (measured: 6.83 alone vs 6.88 batched). Same inputs always give the same output.
        assertThat(batched).isEqualTo(alone, org.assertj.core.data.Offset.offset(0.15));
    }
}
