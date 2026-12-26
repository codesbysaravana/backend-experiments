package org.agent.inference.scheduler;

import java.util.concurrent.CompletableFuture;

import org.agent.inference.model.InferenceRequest;
import org.agent.inference.model.InferenceResult;

public interface InferenceScheduler extends AutoCloseable {
    CompletableFuture<InferenceResult> submit(InferenceRequest request);

    SchedulerStats stats();

    @Override
    void close();
}

//autoclosable is AutoCloseable is Java’s built-in interface for anything that needs cleanup when you’re done with it (like sockets, files, or background worker threads).