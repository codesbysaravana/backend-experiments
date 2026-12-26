package org.agent.inference.benchmark;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.locks.LockSupport;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.agent.inference.model.FakeLLMEngine;
import org.agent.inference.model.InferenceRequest;
import org.agent.inference.model.InferenceResult;
import org.agent.inference.scheduler.ContinuousBatchScheduler;
import org.agent.inference.scheduler.InferenceScheduler;
import org.agent.inference.scheduler.SchedulerStats;
import org.agent.inference.scheduler.StaticBatchScheduler;
import org.agent.inference.server.InferenceHttpServer;

public final class BatchingBenchmark {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private BatchingBenchmark() {}

    public static void main(String[] args) throws Exception {
        FakeLLMEngine engine = FakeLLMEngine.defaultConfig();
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        runStaticVsContinuousExperiment(engine, client);
        runKvBudgetPressureExperiment(engine, client);
        runThroughputVsLatencySweep(engine, client);
    }

    private static void runStaticVsContinuousExperiment(FakeLLMEngine engine, HttpClient client)
            throws Exception {
        int maxBatchSize = 8;
        long kvBudget = 2048;
        long batchWindowMillis = 8;
        double targetRps = 60.0;
        List<InferenceRequest> workload = WorkloadGenerator.mixedWorkload(48, 42L);

        System.out.println("\n=== Experiment 1: Static vs Continuous Batching (Mixed Short/Long, 60 req/s) ===");
        System.out.printf("Workload: %d requests (75%% short 4-16 tok, 25%% long 48-96 tok), maxBatch=%d, kvBudget=%d%n%n",
                workload.size(), maxBatchSize, kvBudget);

        BenchmarkMetrics staticMetrics = runOverHttp(
                "Static",
                new StaticBatchScheduler(engine, maxBatchSize, kvBudget, batchWindowMillis),
                client,
                workload,
                targetRps);

        BenchmarkMetrics continuousMetrics = runOverHttp(
                "Continuous",
                new ContinuousBatchScheduler(engine, maxBatchSize, kvBudget),
                client,
                workload,
                targetRps);

        printDetailedMetrics(staticMetrics);
        printDetailedMetrics(continuousMetrics);

        System.out.printf("%nSummary: Continuous delivers %.2fx throughput (%.1f vs %.1f tok/s) "
                        + "with %.2fx lower E2E p95 latency (%.1f ms vs %.1f ms)%n",
                continuousMetrics.tokensPerSecond() / staticMetrics.tokensPerSecond(),
                continuousMetrics.tokensPerSecond(),
                staticMetrics.tokensPerSecond(),
                staticMetrics.e2eP95Millis() / continuousMetrics.e2eP95Millis(),
                continuousMetrics.e2eP95Millis(),
                staticMetrics.e2eP95Millis());
    }

    private static void runKvBudgetPressureExperiment(FakeLLMEngine engine, HttpClient client)
            throws Exception {
        int maxBatchSize = 8;
        List<InferenceRequest> workload = WorkloadGenerator.uniformWorkload(24, 96, 48);

        System.out.println("\n=== Experiment 2: KV Cache Budget Pressure (Continuous Batching) ===");
        System.out.printf("Workload: %d requests (96 prompt + 48 output = 144 peak KV each), maxBatch=%d%n%n",
                workload.size(), maxBatchSize);

        BenchmarkMetrics generous = runOverHttp(
                "Generous KV (2048)",
                new ContinuousBatchScheduler(engine, maxBatchSize, 2048),
                client,
                workload,
                0.0);

        BenchmarkMetrics tight = runOverHttp(
                "Tight KV (420)",
                new ContinuousBatchScheduler(engine, maxBatchSize, 420),
                client,
                workload,
                0.0);

        printDetailedMetrics(generous);
        printDetailedMetrics(tight);
    }

    private static void runThroughputVsLatencySweep(FakeLLMEngine engine, HttpClient client)
            throws Exception {
        List<InferenceRequest> workload = WorkloadGenerator.mixedWorkload(40, 7L);
        long kvBudget = 4096;
        double tpotP95SloMillis = 12.0;
        int[] batchSizes = {1, 2, 4, 8, 16};

        System.out.println("\n=== Experiment 3: Throughput vs Latency Sweep (Continuous, TPOT p95 SLO <= 12.0 ms) ===");
        System.out.printf("%-10s %-12s %-12s %-12s %-12s %-12s%n",
                "BatchSize", "Tok/s", "TTFT p95", "TPOT p95", "E2E p95", "Meets SLO");

        BenchmarkMetrics bestWithinSlo = null;
        for (int batchSize : batchSizes) {
            BenchmarkMetrics m = runOverHttp(
                    "batch=" + batchSize,
                    new ContinuousBatchScheduler(engine, batchSize, kvBudget),
                    client,
                    workload,
                    0.0);
            boolean meetsSlo = m.tpotP95Millis() <= tpotP95SloMillis;
            if (meetsSlo && (bestWithinSlo == null || m.tokensPerSecond() > bestWithinSlo.tokensPerSecond())) {
                bestWithinSlo = m;
            }
            System.out.printf("%-10d %-12.1f %-12.1f %-12.2f %-12.1f %-12s%n",
                    batchSize, m.tokensPerSecond(), m.ttftP95Millis(), m.tpotP95Millis(),
                    m.e2eP95Millis(), meetsSlo ? "YES" : "NO");
        }

        if (bestWithinSlo != null) {
            System.out.printf("%nBest throughput meeting TPOT p95 <= %.1f ms: %.1f tok/s (%s, TPOT p95=%.2f ms, E2E p95=%.1f ms)%n",
                    tpotP95SloMillis, bestWithinSlo.tokensPerSecond(),
                    bestWithinSlo.label(), bestWithinSlo.tpotP95Millis(), bestWithinSlo.e2eP95Millis());
        }
    }

    private static BenchmarkMetrics runOverHttp(
            String label,
            InferenceScheduler scheduler,
            HttpClient client,
            List<InferenceRequest> workload,
            double targetRps) throws Exception {
        try (InferenceHttpServer server = new InferenceHttpServer(scheduler)) {
            URI generateUri = URI.create(server.baseUrl() + "/generate");
            URI statsUri = URI.create(server.baseUrl() + "/stats");

            // Warm up one request excluded from timing? Keep benchmark deterministic by warming HTTP client.
            List<CompletableFuture<InferenceResult>> futures = new ArrayList<>(workload.size());
            long intervalNanos = targetRps > 0 ? Math.round(1_000_000_000.0 / targetRps) : 0L;

            long startedNanos = System.nanoTime();
            long nextSendNanos = startedNanos;
            for (InferenceRequest request : workload) {
                if (intervalNanos > 0) {
                    long waitNanos = nextSendNanos - System.nanoTime();
                    if (waitNanos > 0) {
                        LockSupport.parkNanos(waitNanos);
                    }
                    nextSendNanos += intervalNanos;
                }
                futures.add(sendGenerate(client, generateUri, request));
            }

            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
            long elapsedNanos = System.nanoTime() - startedNanos;

            List<InferenceResult> results = futures.stream()
                    .map(CompletableFuture::join)
                    .toList();
            SchedulerStats stats = fetchStats(client, statsUri);
            return BenchmarkMetrics.compute(label, results, elapsedNanos, stats);
        }
    }

    private static CompletableFuture<InferenceResult> sendGenerate(
            HttpClient client, URI uri, InferenceRequest request) {
        final String payload;
        try {
            payload = MAPPER.writeValueAsString(request);
        } catch (IOException e) {
            return CompletableFuture.failedFuture(e);
        }

        HttpRequest httpRequest = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();

        return client.sendAsync(httpRequest, HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> {
                    if (response.statusCode() != 200) {
                        throw new CompletionException(new IllegalStateException(
                                "POST /generate returned HTTP " + response.statusCode()
                                        + ": " + response.body()));
                    }
                    try {
                        return MAPPER.readValue(response.body(), InferenceResult.class);
                    } catch (IOException e) {
                        throw new CompletionException(e);
                    }
                });
    }

    private static SchedulerStats fetchStats(HttpClient client, URI statsUri)
            throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(statsUri)
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        HttpResponse<String> response = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("GET /stats returned HTTP " + response.statusCode());
        }
        return MAPPER.readValue(response.body(), SchedulerStats.class);
    }

    private static void printDetailedMetrics(BenchmarkMetrics m) {
        SchedulerStats s = m.stats();
        System.out.printf(
                "%-18s | %7.1f tok/s | E2E p50/p95: %6.1f / %6.1f ms | TTFT p95: %6.1f ms | TPOT p95: %5.2f ms%n"
                        + "                   | active peak: %2d | KV peak: %4d/%4d (%.0f%%) | pad waste: %4.1f%% | deferrals: %d | preemptions: %d (recomputed %d tok)%n",
                m.label(),
                m.tokensPerSecond(),
                m.e2eP50Millis(),
                m.e2eP95Millis(),
                m.ttftP95Millis(),
                m.tpotP95Millis(),
                s.peakActiveSequences(),
                s.peakKvTokens(),
                s.kvBudgetTokens(),
                s.peakKvUtilization() * 100.0,
                s.paddingWasteRatio() * 100.0,
                s.admissionDeferrals(),
                s.preemptions(),
                s.recomputedTokens());
    }
}
