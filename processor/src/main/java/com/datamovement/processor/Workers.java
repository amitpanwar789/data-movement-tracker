package com.datamovement.processor;

import com.datamovement.processor.ingest.ScanQueue;
import com.datamovement.processor.lineage.Linker;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** What happens after an event is stored: its file is read, and then its links are added. */
@Configuration
class Workers {

    @Bean
    BackgroundWorkers scanWorkers(ScanQueue queue, TrackerProperties properties) {
        return new BackgroundWorkers("scanner", properties.scan().workers(), queue::scanNext);
    }

    @Bean
    BackgroundWorkers linkWorkers(Linker linker, TrackerProperties properties) {
        return new BackgroundWorkers("linker", properties.linkWorkers(), linker::linkNext);
    }
}
