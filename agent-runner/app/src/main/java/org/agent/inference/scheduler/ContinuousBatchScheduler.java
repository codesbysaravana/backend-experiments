package org.agent.inference.scheduler;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;

import org.agent.inference.model.FakeLLMEngine;
import org.agent.inference.model.InferenceRequest;
import org.agent.inference.model.InferenceResult;

public final class ContinuousBatchScheduler extends AbstractInferenceScheduler {
    private static final class SequenceState {
        final PendingRequest pending;
        int effectivePromptTokens;
        int remainingOutputTokens;
        int totalGeneratedTokens;
        long firstTokenAtNanos;

        SequenceState(PendingRequest pending) {
            this.pending = pending;
            this.effectivePromptTokens = pending.request().promptTokens();
            this.remainingOutputTokens = pending.request().outputTokens();
        }

        int currentKvTokens() {
            return effectivePromptTokens;
        }
    }

    public ContinuousBatchScheduler(
            FakeLLMEngine engine,
            int maxBatchSize,
            long kvBudgetTokens) {
        super(engine, maxBatchSize, kvBudgetTokens);
        startWorker("continuous-batch-scheduler");
    }

    @Override
    protected void runLoop() throws InterruptedException {
        List<SequenceState> active = new ArrayList<>(maxBatchSize);
        Deque<SequenceState> waiting = new ArrayDeque<>();
        long activeKvTokens = 0;

        try {
            while (!Thread.currentThread().isInterrupted()) {
                if (active.isEmpty() && waiting.isEmpty()) {
                    waiting.addLast(new SequenceState(queue.take()));
                }
                drainQueue(waiting);

                int prefillPromptTokens = 0;
                while (active.size() < maxBatchSize && !waiting.isEmpty()) {
                    SequenceState candidate = waiting.peekFirst();
                    long neededKv = (long) candidate.effectivePromptTokens + 1;
                    if (activeKvTokens + neededKv > kvBudgetTokens) {
                        if (active.isEmpty()) {
                            waiting.pollFirst();
                            candidate.pending.future().completeExceptionally(new IllegalStateException(
                                    "Sequence KV usage exceeded kvBudgetTokens (" + kvBudgetTokens + ")"));
                            continue;
                        }
                        recordAdmissionDeferral();
                        break;
                    }
                    waiting.pollFirst();
                    active.add(candidate);
                    activeKvTokens += candidate.effectivePromptTokens;
                    prefillPromptTokens += candidate.effectivePromptTokens;
                }

                if (prefillPromptTokens > 0) {
                    engine.runPrefill(prefillPromptTokens);
                }

                if (active.isEmpty()) {
                    continue;
                }

                // Every active sequence needs 1 new KV slot for the token produced by this decode step.
                while (activeKvTokens + active.size() > kvBudgetTokens && active.size() > 1) {
                    SequenceState victim = active.remove(active.size() - 1);
                    int freedKv = victim.currentKvTokens();
                    activeKvTokens -= freedKv;
                    recordPreemption(freedKv);
                    waiting.addFirst(victim);
                }

                if (activeKvTokens + active.size() > kvBudgetTokens) {
                    SequenceState oversized = active.remove(0);
                    activeKvTokens -= oversized.currentKvTokens();
                    oversized.pending.future().completeExceptionally(new IllegalStateException(
                            "Sequence KV usage exceeded kvBudgetTokens (" + kvBudgetTokens + ")"));
                    continue;
                }

                long stepKvTokens = activeKvTokens + active.size();
                recordBatchStep(active.size(), stepKvTokens);
                engine.runDecodeStep(active.size(), stepKvTokens);

                long now = System.nanoTime();
                activeKvTokens = stepKvTokens;

                Iterator<SequenceState> iterator = active.iterator();
                while (iterator.hasNext()) {
                    SequenceState seq = iterator.next();
                    seq.effectivePromptTokens++;
                    seq.remainingOutputTokens--;
                    seq.totalGeneratedTokens++;
                    if (seq.totalGeneratedTokens == 1) {
                        seq.firstTokenAtNanos = now;
                    }
                    if (seq.remainingOutputTokens == 0) {
                        InferenceRequest req = seq.pending.request();
                        activeKvTokens -= seq.currentKvTokens();
                        recordCompletion(req.outputTokens(), 0);
                        seq.pending.future().complete(new InferenceResult(
                                req.id(),
                                req.promptTokens(),
                                req.outputTokens(),
                                seq.pending.submittedAtNanos(),
                                seq.firstTokenAtNanos,
                                now));
                        iterator.remove();
                    }
                }
            }
        } catch (InterruptedException e) {
            RuntimeException stopError = new IllegalStateException("Scheduler stopped while sequences were active");
            for (SequenceState seq : active) {
                seq.pending.future().completeExceptionally(stopError);
            }
            for (SequenceState seq : waiting) {
                seq.pending.future().completeExceptionally(stopError);
            }
            throw e;
        }
    }

    private void drainQueue(Deque<SequenceState> waiting) {
        PendingRequest pending;
        while ((pending = queue.poll()) != null) {
            waiting.addLast(new SequenceState(pending));
        }
    }
}
