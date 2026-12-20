package com.example.ragchat.ingest;

import com.example.ragchat.config.AppProperties;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** Indexes new/changed documents when the app starts (unchanged ones are skipped by content hash). */
@Component
public class IngestRunner implements ApplicationRunner {

    private final AppProperties props;
    private final IngestionService ingestion;

    public IngestRunner(AppProperties props, IngestionService ingestion) {
        this.props = props;
        this.ingestion = ingestion;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (props.ingestOnStartup()) {
            ingestion.ingest(false);
        }
    }
}
