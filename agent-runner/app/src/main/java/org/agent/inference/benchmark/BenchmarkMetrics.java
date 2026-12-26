package org.agent.inference.benchmark;

import java.util.Arrays;
import java.util.List;

import org.agent.inference.model.InferenceResult;
import org.agent.inference.scheduler.SchedulerStats;

public record BenchmarkMetrics(
        String label,
        int requestCount,
        long totalOutputTokens,
        double elapsedMillis,
        double tokensPerSecond,
        double requestsPerSecond,
        double ttftP50Millis,
        double ttftP95Millis,
        double tpotP50Millis,
        double tpotP95Millis,
        double e2eP50Millis,
        double e2eP95Millis,
        SchedulerStats stats) {

    public static BenchmarkMetrics compute(
            String label,
            List<InferenceResult> results,
            long elapsedNanos,
            SchedulerStats stats) {
        if (results.isEmpty()) {
            throw new IllegalArgumentException("results must not be empty");
        }

        double[] ttft = new double[results.size()];
        double[] tpot = new double[results.size()];
        double[] e2e = new double[results.size()];
        long totalTokens = 0;

        for (int i = 0; i < results.size(); i++) {
            InferenceResult r = results.get(i);
            totalTokens += r.generatedTokens();
            ttft[i] = r.ttftNanos() / 1_000_000.0;
            tpot[i] = r.tpotNanos() / 1_000_000.0;
            e2e[i] = r.e2eLatencyNanos() / 1_000_000.0;
        }

        Arrays.sort(ttft);
        Arrays.sort(tpot);
        Arrays.sort(e2e);

        double elapsedSeconds = elapsedNanos / 1_000_000_000.0;
        return new BenchmarkMetrics(
                label,
                results.size(),
                totalTokens,
                elapsedNanos / 1_000_000.0,
                totalTokens / elapsedSeconds,
                results.size() / elapsedSeconds,
                percentile(ttft, 0.50),
                percentile(ttft, 0.95),
                percentile(tpot, 0.50),
                percentile(tpot, 0.95),
                percentile(e2e, 0.50),
                percentile(e2e, 0.95),
                stats);
    }

    private static double percentile(double[] sorted, double q) {
        int index = (int) Math.ceil(sorted.length * q) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, index))];
    }
}
