package org.agent.inference.model;

public record InferenceResult(
        String requestId,
        int promptTokens,
        int generatedTokens,
        long submittedAtNanos,
        long firstTokenAtNanos,
        long completedAtNanos) {

    public long ttftNanos() {
        return firstTokenAtNanos - submittedAtNanos;
    }

    public long e2eLatencyNanos() {
        return completedAtNanos - submittedAtNanos;
    }

    public double tpotNanos() {
        if (generatedTokens <= 1) {
            return 0.0;
        }
        return (double) (completedAtNanos - firstTokenAtNanos) / (generatedTokens - 1);
    }
}