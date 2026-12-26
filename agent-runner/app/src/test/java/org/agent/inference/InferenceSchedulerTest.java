package org.agent.inference;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.agent.inference.model.FakeLLMEngine;
import org.agent.inference.model.InferenceRequest;
import org.agent.inference.model.InferenceResult;
import org.agent.inference.scheduler.ContinuousBatchScheduler;
import org.agent.inference.scheduler.SchedulerStats;
import org.agent.inference.scheduler.StaticBatchScheduler;
import org.agent.inference.server.InferenceHttpServer;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class InferenceSchedulerTest {
    private static FakeLLMEngine fastTestEngine() {
        return new FakeLLMEngine(
                1_000_000L, // 1 ms base prefill
                10_000L,    // 0.01 ms per prompt token
                1_500_000L, // 1.5 ms base decode
                100_000L,   // 0.1 ms per batch seq
                1_000L      // 0.001 ms per KV token
        );
    }

    @Test
    public void staticSchedulerPadsShortRequestsBehindLongRequests() throws Exception {
        try (StaticBatchScheduler scheduler = new StaticBatchScheduler(fastTestEngine(), 4, 252, 20)) {
            CompletableFuture<InferenceResult> shortFuture =
                    scheduler.submit(new InferenceRequest("short", 10, 2));
            CompletableFuture<InferenceResult> longFuture =
                    scheduler.submit(new InferenceRequest("long", 10, 12));

            InferenceResult shortResult = shortFuture.get();
            InferenceResult longResult = longFuture.get();
            SchedulerStats stats = scheduler.stats();

            assertEquals(2, shortResult.generatedTokens());
            assertEquals(12, longResult.generatedTokens());
            assertEquals(2, stats.completedRequests());
            assertEquals(10L, stats.paddedTokenSlots());
            assertTrue("Expected short request to finish together with long batch",
                    Math.abs(longResult.completedAtNanos() - shortResult.completedAtNanos()) < 5_000_000L);
        }
    }

    @Test
    public void continuousSchedulerRetiresShortRequestsEarlyWithoutPadding() throws Exception {
        try (ContinuousBatchScheduler scheduler = new ContinuousBatchScheduler(fastTestEngine(), 4, 256)) {
            CompletableFuture<InferenceResult> longFuture =
                    scheduler.submit(new InferenceRequest("long", 10, 15));
            CompletableFuture<InferenceResult> shortFuture =
                    scheduler.submit(new InferenceRequest("short", 10, 2));

            InferenceResult shortResult = shortFuture.get();
            InferenceResult longResult = longFuture.get();
            SchedulerStats stats = scheduler.stats();

            assertEquals(2, shortResult.generatedTokens());
            assertEquals(15, longResult.generatedTokens());
            assertEquals(0L, stats.paddedTokenSlots());
            assertTrue("Short request must complete well before long request",
                    shortResult.completedAtNanos() < longResult.completedAtNanos());
        }
    }

    @Test
    public void continuousSchedulerEnforcesKvBudgetWithDeferralsAndPreemption() throws Exception {
        // Each request starts at 40 KV tokens and grows to 60 (40 + 20).
        // With budget = 100, 2 requests fit initially (40+1 + 40+1 <= 100), 3rd is deferred,
        // and as those 2 grow past 50 each (total > 100), 1 must be preempted!
        try (ContinuousBatchScheduler scheduler = new ContinuousBatchScheduler(fastTestEngine(), 4, 100)) {
            List<CompletableFuture<InferenceResult>> futures = List.of(
                    scheduler.submit(new InferenceRequest("r1", 40, 20)),
                    scheduler.submit(new InferenceRequest("r2", 40, 20)),
                    scheduler.submit(new InferenceRequest("r3", 40, 20))
            );

            for (CompletableFuture<InferenceResult> f : futures) {
                assertEquals(20, f.get().generatedTokens());
            }

            SchedulerStats stats = scheduler.stats();
            assertEquals(3, stats.completedRequests());
            assertTrue("Peak KV must never exceed kvBudgetTokens",
                    stats.peakKvTokens() <= stats.kvBudgetTokens());
            assertTrue("Tight KV budget should cause admission deferrals or preemptions",
                    stats.admissionDeferrals() > 0 || stats.preemptions() > 0);
            assertTrue("Tight KV budget should trigger mid-decode preemption",
                    stats.preemptions() > 0);
            assertTrue("Preempted tokens must be accounted as recomputedTokens",
                    stats.recomputedTokens() > 0);
        }
    }

    @Test
    public void httpServerHandlesGenerateStatsValidationAndKvLimit() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        try (InferenceHttpServer server = new InferenceHttpServer(
                new ContinuousBatchScheduler(fastTestEngine(), 4, 64))) {
            HttpRequest validReq = HttpRequest.newBuilder(URI.create(server.baseUrl() + "/generate"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            mapper.writeValueAsString(new InferenceRequest("http-1", 16, 4))))
                    .build();
            HttpResponse<String> validResp = client.send(validReq, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, validResp.statusCode());
            InferenceResult result = mapper.readValue(validResp.body(), InferenceResult.class);
            assertEquals("http-1", result.requestId());
            assertEquals(4, result.generatedTokens());

            HttpRequest badReq = HttpRequest.newBuilder(URI.create(server.baseUrl() + "/generate"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"id\":\"\"}"))
                    .build();
            assertEquals(400, client.send(badReq, HttpResponse.BodyHandlers.ofString()).statusCode());

            HttpRequest oversizedReq = HttpRequest.newBuilder(URI.create(server.baseUrl() + "/generate"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            mapper.writeValueAsString(new InferenceRequest("too-big", 80, 4))))
                    .build();
            assertEquals(429, client.send(oversizedReq, HttpResponse.BodyHandlers.ofString()).statusCode());

            HttpRequest statsReq = HttpRequest.newBuilder(URI.create(server.baseUrl() + "/stats"))
                    .GET()
                    .build();
            HttpResponse<String> statsResp = client.send(statsReq, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, statsResp.statusCode());
            SchedulerStats stats = mapper.readValue(statsResp.body(), SchedulerStats.class);
            assertEquals(1, stats.completedRequests());
        }
    }
}
