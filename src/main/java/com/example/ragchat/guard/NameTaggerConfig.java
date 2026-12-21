package com.example.ragchat.guard;

import com.example.ragchat.config.NameRedactionProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Chooses the name recogniser: the model when {@code app.redaction.names.enabled} is true, none otherwise. */
@Configuration
public class NameTaggerConfig {

    private static final Logger log = LoggerFactory.getLogger(NameTaggerConfig.class);

    @Bean
    public NameTagger nameTagger(NameRedactionProperties props, MeterRegistry registry) {
        if (!props.enabled()) {
            log.info("Name redaction is OFF (app.redaction.names.enabled=false): people's names are NOT redacted, only the patterns are");
            return NameTagger.NONE;
        }
        return new OnnxNameTagger(props.modelDir(), props.threads(), registry);
    }
}
