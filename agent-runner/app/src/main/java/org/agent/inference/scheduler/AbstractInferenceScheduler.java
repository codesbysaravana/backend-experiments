package org.agent.inference.scheduler;

import java.util.Collection;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.agent.inference.model.FakeLLMEngine;
import org.agent.inference.model.InferenceRequest;
import org.agent.inference.model.InferenceResult;

abstract class AbstractInferenceScheduler implements InferenceScheduler {
    protected record PendingRequest(
            InferenceRequest request,
            long submittedAtNanos,
            CompletableFuture<InferenceResult> future) {}

    protected final FakeLLMEngine engine;
    protected final int maxBatchSize;
    protected final long kvBudgetTokens;
    protected final BlockingQueue<PendingRequest> queue = new LinkedBlockingQueue<>();

    private final AtomicLong completedRequests = new AtomicLong();
    private final AtomicLong totalGeneratedTokens = new AtomicLong();
    private final AtomicLong paddedTokenSlots = new AtomicLong();
    private final AtomicInteger peakActiveSequences = new AtomicInteger();
    private final AtomicLong peakKvTokens = new AtomicLong();
    private final AtomicLong admissionDeferrals = new AtomicLong();
    private final AtomicLong preemptions = new AtomicLong();
    private final AtomicLong recomputedTokens = new AtomicLong();

    private volatile boolean closed;
    private Thread worker;

    AbstractInferenceScheduler(FakeLLMEngine engine, int maxBatchSize, long kvBudgetTokens) {
        this.engine = Objects.requireNonNull(engine, "engine must not be null");
        if (maxBatchSize < 1) {
            throw new IllegalArgumentException("maxBatchSize must be at least 1");
        }
        if (kvBudgetTokens < 2) {
            throw new IllegalArgumentException("kvBudgetTokens must be at least 2");
        }
        this.maxBatchSize = maxBatchSize;
        this.kvBudgetTokens = kvBudgetTokens;
    }

    protected final void startWorker(String threadName) {
        worker = new Thread(this::runWorker, threadName);
        worker.start();
    }

    private void runWorker() {
        try {
            runLoop();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            failQueued(e);
            throw e;
        }
    }

    protected abstract void runLoop() throws InterruptedException;

    protected void validateForScheduler(InferenceRequest request) {
        if ((long) request.promptTokens() + 1 > kvBudgetTokens) {
            throw new IllegalArgumentException(
                    "Request promptTokens + 1 exceeds kvBudgetTokens (" + kvBudgetTokens + ")");
        }
    }

    @Override
    public final synchronized CompletableFuture<InferenceResult> submit(InferenceRequest request) {
        if (closed) {
            return CompletableFuture.failedFuture(new IllegalStateException("Scheduler is closed"));
        }
        try {
            Objects.requireNonNull(request, "request must not be null");
            validateForScheduler(request);
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }

        PendingRequest pending = new PendingRequest(request, System.nanoTime(), new CompletableFuture<>());
        queue.add(pending);
        return pending.future();
    }

    protected final void recordBatchStep(int activeSequences, long activeKvTokens) {
        peakActiveSequences.accumulateAndGet(activeSequences, Math::max);
        peakKvTokens.accumulateAndGet(activeKvTokens, Math::max);
    }

    protected final void recordCompletion(int generatedTokens, long paddingSlots) {
        completedRequests.incrementAndGet();
        totalGeneratedTokens.addAndGet(generatedTokens);
        if (paddingSlots > 0) {
            paddedTokenSlots.addAndGet(paddingSlots);
        }
    }

    protected final void recordAdmissionDeferral() {
        admissionDeferrals.incrementAndGet();
    }

    protected final void recordPreemption(long lostTokens) {
        preemptions.incrementAndGet();
        recomputedTokens.addAndGet(lostTokens);
    }

    protected static void failPending(Collection<PendingRequest> items, RuntimeException error) {
        for (PendingRequest pending : items) {
            pending.future().completeExceptionally(error);
        }
    }

    private void failQueued(RuntimeException error) {
        PendingRequest pending;
        while ((pending = queue.poll()) != null) {
            pending.future().completeExceptionally(error);
        }
    }

    @Override
    public final SchedulerStats stats() {
        return new SchedulerStats(
                completedRequests.get(),
                totalGeneratedTokens.get(),
                paddedTokenSlots.get(),
                peakActiveSequences.get(),
                peakKvTokens.get(),
                kvBudgetTokens,
                admissionDeferrals.get(),
                preemptions.get(),
                recomputedTokens.get());
    }

    @Override
    public final synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (worker != null) {
            worker.interrupt();
            try {
                worker.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while stopping scheduler", e);
            }
        }
        failQueued(new IllegalStateException("Scheduler was closed before request completion"));
    }
}
