package com.datamovement.processor;

import java.time.Duration;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Threads that work through a list in the database. More instances of the service simply add workers. The work
 * does one item, and returns false when there is none left for now.
 */
public class BackgroundWorkers implements InitializingBean, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(BackgroundWorkers.class);
    private static final Duration PAUSE = Duration.ofMillis(100);

    private final String name;
    private final int count;
    private final BooleanSupplier work;
    private final ThreadPoolTaskScheduler threads = new ThreadPoolTaskScheduler();
    private volatile boolean stopping;

    public BackgroundWorkers(String name, int count, BooleanSupplier work) {
        this.name = name;
        this.count = count;
        this.work = work;
    }

    @Override
    public void afterPropertiesSet() {
        threads.setPoolSize(Math.max(1, count));
        threads.setThreadNamePrefix(name + "-");
        threads.setWaitForTasksToCompleteOnShutdown(true);
        threads.setAwaitTerminationSeconds(10);
        threads.initialize();
        for (int i = 0; i < count; i++) {
            threads.scheduleWithFixedDelay(this::workUntilDone, PAUSE);
        }
    }

    @Override
    public void destroy() {
        stopping = true;
        threads.shutdown();
    }

    private void workUntilDone() {
        try {
            while (!stopping && work.getAsBoolean()) {
                // The next item.
            }
        } catch (RuntimeException e) {
            log.warn("The {} failed, will try again: {}", name, Failures.describe(e));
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
