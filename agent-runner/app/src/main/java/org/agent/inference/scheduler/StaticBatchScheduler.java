package org.agent.inference.scheduler;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.agent.inference.model.FakeLLMEngine;
import org.agent.inference.model.InferenceRequest;
import org.agent.inference.model.InferenceResult;

public final class StaticBatchScheduler extends AbstractInferenceScheduler {
    private final long batchWindowMillis;

    public StaticBatchScheduler(
            FakeLLMEngine engine,
            int maxBatchSize,
            long kvBudgetTokens,
            long batchWindowMillis) {
        super(engine, maxBatchSize, kvBudgetTokens);
        if (batchWindowMillis < 0) {
            throw new IllegalArgumentException("batchWindowMillis must not be negative");
        }
        this.batchWindowMillis = batchWindowMillis;
        startWorker("static-batch-scheduler");
    }

    @Override
    protected void validateForScheduler(InferenceRequest request) {
        long fullReservation = (long) request.promptTokens() + request.outputTokens();
        if (fullReservation > kvBudgetTokens) {
            throw new IllegalArgumentException(
                    "Request promptTokens + outputTokens (" + fullReservation
                            + ") exceeds kvBudgetTokens (" + kvBudgetTokens + ")");
        }
    }

    @Override
    protected void runLoop() throws InterruptedException {
        Deque<PendingRequest> deferred = new ArrayDeque<>();
        while (!Thread.currentThread().isInterrupted()) {
            List<PendingRequest> batch = collectBatch(deferred);
            try {
                executeBatch(batch);
            } catch (InterruptedException e) {
                RuntimeException stopError = new IllegalStateException("Scheduler stopped mid-batch");
                failPending(batch, stopError);
                failPending(deferred, stopError);
                throw e;
            }
        }
    }

    private List<PendingRequest> collectBatch(Deque<PendingRequest> deferred)
            throws InterruptedException {
        PendingRequest first = deferred.pollFirst();
        if (first == null) {
            first = queue.take();
        }

        List<PendingRequest> batch = new ArrayList<>(maxBatchSize);
        batch.add(first);
        long batchReservedKv = fullReservation(first.request());

        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(batchWindowMillis);
        while (batch.size() < maxBatchSize) {
            PendingRequest next = deferred.pollFirst();
            if (next == null) {
                if (batchWindowMillis == 0) {
                    next = queue.poll();
                } else {
                    long remainingNanos = deadlineNanos - System.nanoTime();
                    if (remainingNanos <= 0) {
                        break;
                    }
                    next = queue.poll(remainingNanos, TimeUnit.NANOSECONDS);
                }
            }
            if (next == null) {
                break;
            }

            long nextKv = fullReservation(next.request());
            if (batchReservedKv + nextKv > kvBudgetTokens) {
                deferred.addFirst(next);
                recordAdmissionDeferral();
                break;
            }
            batch.add(next);
            batchReservedKv += nextKv;
        }
        return batch;
    }

    private void executeBatch(List<PendingRequest> batch) throws InterruptedException {
        int totalPromptTokens = 0;
        int maxOutputTokens = 0;
        for (PendingRequest pending : batch) {
            totalPromptTokens += pending.request().promptTokens();
            maxOutputTokens = Math.max(maxOutputTokens, pending.request().outputTokens());
        }

        engine.runPrefill(totalPromptTokens);

        long firstTokenAtNanos = 0;
        for (int step = 1; step <= maxOutputTokens; step++) {
            long activeKvTokens = 0;
            for (PendingRequest pending : batch) {
                InferenceRequest req = pending.request();
                activeKvTokens += req.promptTokens() + Math.min(step, req.outputTokens());
            }
            recordBatchStep(batch.size(), activeKvTokens);
            engine.runDecodeStep(batch.size(), activeKvTokens);
            if (step == 1) {
                firstTokenAtNanos = System.nanoTime();
            }
        }

        long completedAtNanos = System.nanoTime();
        for (PendingRequest pending : batch) {
            InferenceRequest req = pending.request();
            long padding = maxOutputTokens - req.outputTokens();
            recordCompletion(req.outputTokens(), padding);
            pending.future().complete(new InferenceResult(
                    req.id(),
                    req.promptTokens(),
                    req.outputTokens(),
                    pending.submittedAtNanos(),
                    firstTokenAtNanos,
                    completedAtNanos));
        }
    }

    private static long fullReservation(InferenceRequest request) {
        return (long) request.promptTokens() + request.outputTokens();
    }
}
