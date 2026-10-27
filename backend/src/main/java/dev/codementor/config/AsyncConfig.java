package dev.codementor.config;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// Thread pools used outside the request thread.
// Java 21 virtual threads are ideal here: ingestion and summarisation are I/O bound (HTTP, DB, model calls).
@Configuration
public class AsyncConfig {

    // Executor that runs ingestion jobs; concurrency is bounded separately by a semaphore in IngestionWorker.
    @Bean(destroyMethod = "close")
    public ExecutorService ingestionExecutor() {
        return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("ingest-", 0).factory());
    }

    // Executor for small background tasks such as summarising long conversations.
    @Bean(destroyMethod = "close")
    public ExecutorService backgroundExecutor() {
        return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("bg-", 0).factory());
    }
}
