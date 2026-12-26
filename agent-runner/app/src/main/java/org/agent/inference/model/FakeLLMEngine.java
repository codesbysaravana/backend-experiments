package org.agent.inference.model;

import java.time.Duration;

public final class FakeLLMEngine {
    private final long basePrefillNanos;
    private final long perPromptTokenNanos;
    private final long baseDecodeNanos;
    private final long perBatchSeqNanos;
    private final long perKvTokenNanos;

    public FakeLLMEngine(
            long basePrefillNanos,
            long perPromptTokenNanos,
            long baseDecodeNanos,
            long perBatchSeqNanos,
            long perKvTokenNanos) {
        if (basePrefillNanos < 0 || perPromptTokenNanos < 0
                || baseDecodeNanos < 0 || perBatchSeqNanos < 0 || perKvTokenNanos < 0) {
            throw new IllegalArgumentException("Latency parameters must not be negative");
        }
        this.basePrefillNanos = basePrefillNanos;
        this.perPromptTokenNanos = perPromptTokenNanos;
        this.baseDecodeNanos = baseDecodeNanos;
        this.perBatchSeqNanos = perBatchSeqNanos;
        this.perKvTokenNanos = perKvTokenNanos;
    }

    public static FakeLLMEngine defaultConfig() {
        return new FakeLLMEngine(
                2_000_000L,  // 2 ms base prefill
                50_000L,     // 0.05 ms per prompt token
                2_000_000L,  // 2 ms base decode step
                300_000L,    // 0.3 ms per active sequence in batch
                2_000L       // 0.002 ms per active KV token
        );
    }

    public long prefillDelayNanos(int promptTokensInBatch) {
        if (promptTokensInBatch < 0) {
            throw new IllegalArgumentException("promptTokensInBatch must not be negative");
        }
        return basePrefillNanos + perPromptTokenNanos * promptTokensInBatch;
    }

    public long decodeStepDelayNanos(int activeBatchSize, long activeKvTokens) {
        if (activeBatchSize < 0 || activeKvTokens < 0) {
            throw new IllegalArgumentException("activeBatchSize and activeKvTokens must not be negative");
        }
        return baseDecodeNanos
                + perBatchSeqNanos * activeBatchSize
                + perKvTokenNanos * activeKvTokens;
    }

    public void runPrefill(int promptTokensInBatch) throws InterruptedException {
        sleepNanos(prefillDelayNanos(promptTokensInBatch));
    }

    public void runDecodeStep(int activeBatchSize, long activeKvTokens) throws InterruptedException {
        sleepNanos(decodeStepDelayNanos(activeBatchSize, activeKvTokens));
    }

    private static void sleepNanos(long nanos) throws InterruptedException {
        if (nanos > 0) {
            Thread.sleep(Duration.ofNanos(nanos));
        }
    }
}