package com.datamovement.processor.lineage;

import com.datamovement.processor.Failures;
import com.datamovement.processor.TrackerProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

/** Background threads that handle the notes in link_todo. More instances of the service simply add workers. */
@Component
class LinkWorkers {

    private static final Logger log = LoggerFactory.getLogger(LinkWorkers.class);
    private static final Duration PAUSE = Duration.ofMillis(100);

    private final Linker linker;
    private final int count;
    private final ThreadPoolTaskScheduler threads = new ThreadPoolTaskScheduler();
    private volatile boolean stopping;

    LinkWorkers(Linker linker, TrackerProperties properties) {
        this.linker = linker;
        this.count = properties.linkWorkers();
    }

    @PostConstruct
    void start() {
        threads.setPoolSize(Math.max(1, count));
        threads.setThreadNamePrefix("linker-");
        threads.setWaitForTasksToCompleteOnShutdown(true);
        threads.setAwaitTerminationSeconds(10);
        threads.initialize();
        for (int i = 0; i < count; i++) {
            threads.scheduleWithFixedDelay(this::linkAllDue, PAUSE);
        }
    }

    @PreDestroy
    void stop() {
        stopping = true;
        threads.shutdown();
    }

    private void linkAllDue() {
        try {
            while (!stopping && linker.linkNext()) {
                // The next note.
            }
        } catch (RuntimeException e) {
            log.warn("Linking failed, will try again: {}", Failures.describe(e));
            pauseAfterFailure();
        }
    }

    private static void pauseAfterFailure() {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
