package com.example.ragchat.guard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.ragchat.config.NameRedactionProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;

/** The switch: off by default (with the real application.yml), and a start that asked for names but has no model must FAIL, not quietly run without. */
class NameTaggerConfigTest {

    @Configuration
    @EnableConfigurationProperties(NameRedactionProperties.class)
    static class Wiring {
        @Bean
        MeterRegistry registry() {
            return new SimpleMeterRegistry();
        }
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Wiring.class, NameTaggerConfig.class)
            .withInitializer(new ConfigDataApplicationContextInitializer());      // reads the real src/main/resources/application.yml

    @Test
    void theShippedConfigurationHasNameRedactionOff() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(NameRedactionProperties.class).enabled()).isFalse();
            assertThat(ctx.getBean(NameTagger.class)).isSameAs(NameTagger.NONE);
        });
    }

    @Test
    void withNoConfigurationAtAllTheDefaultIsOff() {
        new ApplicationContextRunner().withUserConfiguration(Wiring.class, NameTaggerConfig.class).run(ctx -> {
            assertThat(ctx.getBean(NameRedactionProperties.class).enabled()).isFalse();
            assertThat(ctx.getBean(NameTagger.class)).isSameAs(NameTagger.NONE);
        });
    }

    @Test
    void theShippedConfigurationPointsAtTheFolderTheFetchScriptFills() throws IOException {
        runner.run(ctx -> assertThat(ctx.getBean(NameRedactionProperties.class).modelDir()).isEqualTo("models/xenova-bert-base-ner"));
        assertThat(Files.readString(Path.of("scripts/fetch-ner-model.sh"))).contains("models/xenova-bert-base-ner");
    }

    @Test
    void switchedOnWithoutTheModelTheStartFailsAndNamesTheScript(@TempDir Path empty) {
        runner.withPropertyValues("app.redaction.names.enabled=true", "app.redaction.names.model-dir=" + empty).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(rootMessages(ctx.getStartupFailure())).contains("fetch-ner-model.sh").contains("app.redaction.names.enabled");
        });
    }

    @Test
    void switchedOnWithAModelFolderThatIsNotAModelTheStartFails(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("model_quantized.onnx"), "not a model");
        Files.writeString(dir.resolve("tokenizer.json"), "{}");
        Files.writeString(dir.resolve("config.json"), "{\"id2label\":{\"0\":\"O\",\"1\":\"B-PER\",\"2\":\"I-PER\"}}");
        runner.withPropertyValues("app.redaction.names.enabled=true", "app.redaction.names.model-dir=" + dir).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(rootMessages(ctx.getStartupFailure())).contains("could not be loaded");
        });
    }

    @Test
    void aMissingOrUselessLabelListIsRefusedBeforeTheModelIsLoaded(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("model_quantized.onnx"), "x");
        Files.writeString(dir.resolve("tokenizer.json"), "{}");
        Files.writeString(dir.resolve("config.json"), "{\"id2label\":{\"0\":\"O\",\"1\":\"B-ORG\",\"2\":\"I-ORG\"}}");     // no person label at all
        assertThatThrownBy(() -> new OnnxNameTagger(dir.toString(), 1, new SimpleMeterRegistry()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no PER label");
        Files.writeString(dir.resolve("config.json"), "{}");
        assertThatThrownBy(() -> new OnnxNameTagger(dir.toString(), 1, new SimpleMeterRegistry()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("id2label");
    }

    @Test
    void switchedOffTheModelFolderIsNeverLookedAt() {
        runner.withPropertyValues("app.redaction.names.enabled=false", "app.redaction.names.model-dir=/does/not/exist").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(NameTagger.class)).isSameAs(NameTagger.NONE);
        });
    }

    private static String rootMessages(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            sb.append(c.getMessage()).append(" | ");
        }
        return sb.toString();
    }
}
