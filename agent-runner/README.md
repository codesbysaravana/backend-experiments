# Continuous Batching LLM Scheduler (POC)

A from-scratch Java 21 + Netty experiment inside `agent-runner` comparing **Static Batching** against **Continuous (iteration-level) Batching** under a shared **KV cache token budget**.

It runs two real Netty HTTP inference servers (`POST /generate`, `GET /stats`), drives them with a deterministic mixed short/long workload over HTTP, and measures **throughput (`tok/s`) vs. p95 latency (`TTFT`, `TPOT`, `E2E`)** — including what happens when KV memory fills up mid-generation.

---

## Why Static Batching Stalls (and How Continuous Batching Fixes It)

| Concept | Static Batching (`StaticBatchScheduler`) | Continuous Batching (`ContinuousBatchScheduler`) |
|---|---|---|
| **Scheduling unit** | Whole batch (`max(outputTokens)` steps) | Single decode token step |
| **Short requests mixed with long** | Short requests sit padded until the longest sequence finishes | Finished sequences return immediately and free their slot & KV cache |
| **KV cache allocation** | Reserves `promptTokens + outputTokens` upfront per sequence | Allocates `promptTokens` at prefill, then `+1` KV token per decode step |
| **When KV memory fills** | Next request deferred to the following batch | New arrivals deferred; if concurrent growth hits the budget mid-decode, the newest sequence is preempted (LIFO) and recomputed later |

### The 4 Internals This POC Models

1. **Prefill vs. Decode (`FakeLLMEngine.defaultConfig()`):**
   - **Prefill** (`2.0 ms` base + `0.05 ms` / prompt token): compute-bound, processes all prompt tokens at once, initializes the sequence's KV cache, and sets **TTFT** (Time To First Token). In continuous batching, arriving prompts pause ongoing decodes to prefill.
   - **Decode** (`2.0 ms` base + `0.30 ms` / active sequence + `0.002 ms` / active KV token): memory-bandwidth-bound, generates 1 token per active sequence per step. Loading weights (`baseDecode`) is amortized across the batch, while per-sequence and KV-scan costs grow with batch size.
2. **Batch Padding:** In static batching, pairing a 4-token request with a 96-token request locks that batch slot for 92 padded no-op steps (`68.8%` wasted decode slots in Experiment 1 vs. `0.0%` in continuous batching).
3. **KV Cache Budget & Preemption:** Under tight KV memory (`420` tokens), sequences can fit at admission (`96 + 1` tokens each) and then run out of memory mid-decode as each active sequence grows `+1` token per step. When `activeKvTokens + active.size() > kvBudgetTokens`, `ContinuousBatchScheduler` evicts the most recently admitted sequence, frees its KV cache, and re-prefills its progress once space opens.
4. **Why Throughput and Latency Fight Each Other:** Larger batches amortize the `2.0 ms` decode base cost and boost `tok/s`, until per-sequence overhead and KV-cache scanning stretch each step past your per-token latency (`TPOT`) SLO.

---

## Measured Results

Run via `./gradlew.bat runBenchmark --console=plain`:

### Experiment 1 — Static vs. Continuous Batching (Mixed Short/Long, 60 req/s)

- **Workload:** 48 requests (75% short: `16–64` prompt / `4–16` output; 25% long: `128–320` prompt / `48–96` output)
- **Config:** `maxBatch = 8`, `kvBudget = 2048` tokens, static `batchWindow = 8 ms`

| Scheduler | Throughput | E2E p50 / p95 | TTFT p95 | TPOT p95 | Peak Active | Peak KV | Pad Waste |
|---|---:|---:|---:|---:|---:|---:|---:|
| **Static** | `321.1 tok/s` | `1411.1 / 2650.2 ms` | `2006.0 ms` | `111.94 ms` | `8` | `974 / 2048 (48%)` | `68.8%` |
| **Continuous** | `690.1 tok/s` | `246.8 / 763.0 ms` | `317.4 ms` | `11.01 ms` | `8` | `1395 / 2048 (68%)` | `0.0%` |

> **Result:** Continuous batching delivered **2.15x higher throughput** (`690.1` vs. `321.1 tok/s`) and **3.47x lower E2E p95 latency** (`763.0 ms` vs. `2650.2 ms`).

---

### Experiment 2 — KV Cache Budget Pressure (Continuous Batching)

- **Workload:** 24 requests (`96` prompt + `48` output = `144` peak KV tokens each), `maxBatch = 8`

| KV Budget | Throughput | E2E p50 / p95 | TTFT p95 | TPOT p95 | Peak Active | Peak KV | Deferrals | Preemptions (Recomputed) |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| **Generous (`2048`)** | `957.1 tok/s` | `803.7 / 1193.7 ms` | `845.3 ms` | `8.15 ms` | `8` | `1145 / 2048 (56%)` | `0` | `0` (`0 tok`) |
| **Tight (`420`)** | `590.7 tok/s` | `1001.6 / 1924.4 ms` | `1708.6 ms` | `7.87 ms` | `4` | `419 / 420 (100%)` | `340` | `8` (`832 tok`) |

> **Takeaway:** Tight KV memory caps effective concurrency at `4` sequences instead of `8`, forces `340` admission deferrals, and triggers `8` mid-decode LIFO preemptions (`832` recomputed tokens) — doubling TTFT p95 (`845.3 ms` -> `1708.6 ms`) and cutting throughput by ~38%.

---

### Experiment 3 — Throughput vs. Latency Sweep (`ContinuousBatchScheduler`)

- **Workload:** 40 mixed requests, `kvBudget = 4096`, **SLO:** `TPOT p95 <= 12.0 ms`

| Batch Size | Throughput | TTFT p95 | TPOT p95 | E2E p95 | Meets SLO (`<= 12 ms`) |
|---:|---:|---:|---:|---:|:---:|
| `1` | `259.9 tok/s` | `2329.4 ms` | `3.72 ms` | `2344.3 ms` | `YES` |
| `2` | `402.4 tok/s` | `1527.0 ms` | `5.01 ms` | `1539.5 ms` | `YES` |
| `4` | `581.2 tok/s` | `966.0 ms` | `7.30 ms` | `1047.4 ms` | `YES` |
| **`8`** | **`663.2 tok/s`** | **`609.0 ms`** | **`10.39 ms`** | **`722.0 ms`** | **`YES`** |
| `16` | `643.3 tok/s` | `497.9 ms` | `22.09 ms` | `839.3 ms` | `NO` |

> **Best sustainable operating point:** **`663.2 tok/s` at `batch=8`** (`TPOT p95 = 10.39 ms`, `E2E p95 = 722.0 ms`). Pushing to `batch=16` doubles TPOT p95 (`22.09 ms`, breaking the SLO) and even lowers net throughput due to prefill/KV-scan overhead.

---

## How to Run

```powershell
# Run the 3-experiment HTTP benchmark (Windows)
.\gradlew.bat runBenchmark --console=plain

# Or on macOS/Linux
./gradlew runBenchmark --console=plain

# Existing Netty agent-runner server remains separate on :8081
.\gradlew.bat run
```

---

## File Map

```text
app/src/
├── main/java/org/agent/
│   ├── Main.java                                           # Existing Netty agent-runner harness (:8081)
│   └── inference/
│       ├── model/
│       │   ├── InferenceRequest.java                       # Request record (id, promptTokens, outputTokens)
│       │   ├── InferenceResult.java                        # Timestamps + TTFT, TPOT, E2E helpers
│       │   └── FakeLLMEngine.java                          # Prefill & decode step latency simulator
│       ├── scheduler/
│       │   ├── InferenceScheduler.java                     # AutoCloseable scheduler contract
│       │   ├── SchedulerStats.java                         # Padding, KV peak, deferrals, preemptions
│       │   ├── AbstractInferenceScheduler.java             # Shared queue, worker lifecycle, atomic stats
│       │   ├── StaticBatchScheduler.java                   # Batch-window + static KV reservation scheduler
│       │   └── ContinuousBatchScheduler.java               # Token-step scheduler + LIFO KV preemption
│       ├── server/
│       │   └── InferenceHttpServer.java                    # Netty HTTP server (POST /generate, GET /stats)
│       └── benchmark/
│           ├── WorkloadGenerator.java                      # Deterministic mixed short/long & KV workloads
│           ├── BenchmarkMetrics.java                       # p50/p95 TTFT, TPOT, E2E & tok/s aggregator
│           └── BatchingBenchmark.java                      # 3-experiment HTTP benchmark runner
└── test/java/org/agent/inference/
    └── InferenceSchedulerTest.java                         # JUnit 4 tests for padding, early exit, KV & HTTP
```
