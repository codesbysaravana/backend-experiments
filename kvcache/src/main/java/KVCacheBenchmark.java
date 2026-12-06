
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;

public class KVCacheBenchmark {

    static final int NUM_LAYERS = 12;
    static final int MAX_TOKENS = 2000;
    static final int HIDDEN_DIM = 768;
    static final int FLOATS_PER_LAYER = MAX_TOKENS * HIDDEN_DIM; // 1,536,000 floats (~5.86 MiB)
    static final long BYTES_PER_CACHE = (long) NUM_LAYERS * 2L * FLOATS_PER_LAYER * ValueLayout.JAVA_FLOAT.byteSize();

    static final int SEQUENTIAL_CHATS = 10;
    static final int CONCURRENT_CHATS = 50;

    static final class OnHeapKVCache {

        private final float[][] kLayers = new float[NUM_LAYERS][];
        private final float[][] vLayers = new float[NUM_LAYERS][];
        private int tokenCount = 0;

        OnHeapKVCache() {
            for (int layer = 0; layer < NUM_LAYERS; layer++) {
                kLayers[layer] = new float[FLOATS_PER_LAYER];
                vLayers[layer] = new float[FLOATS_PER_LAYER];
            }
        }

        void put(int token) {
            if (tokenCount >= MAX_TOKENS) {
                throw new IllegalStateException("KV cache full at token " + tokenCount);
            }
            int baseOffset = tokenCount * HIDDEN_DIM;
            for (int layer = 0; layer < NUM_LAYERS; layer++) {
                float[] k = kLayers[layer];
                float[] v = vLayers[layer];
                float kBase = (token * 0.001f) + (layer * 0.1f);
                float vBase = (token * 0.002f) - (layer * 0.1f);
                for (int d = 0; d < HIDDEN_DIM; d++) {
                    k[baseOffset + d] = kBase + d * 1e-4f;
                    v[baseOffset + d] = vBase + d * 1e-4f;
                }
            }
            tokenCount++;
        }

        float read(int layer, int tokenPos, int dim) {
            int idx = tokenPos * HIDDEN_DIM + dim;
            return kLayers[layer][idx] + vLayers[layer][idx];
        }
    }

//OFFHEAP VERSION
    static final class OffHeapKVCache implements AutoCloseable {

        private final Arena arena;
        private final MemorySegment[] kLayers = new MemorySegment[NUM_LAYERS];
        private final MemorySegment[] vLayers = new MemorySegment[NUM_LAYERS];
        private int tokenCount = 0;

        OffHeapKVCache() {
            this.arena = Arena.ofConfined();
            for (int layer = 0; layer < NUM_LAYERS; layer++) {
                kLayers[layer] = arena.allocate(ValueLayout.JAVA_FLOAT, FLOATS_PER_LAYER);
                vLayers[layer] = arena.allocate(ValueLayout.JAVA_FLOAT, FLOATS_PER_LAYER);
            }
        }

        void put(int token) {
            if (tokenCount >= MAX_TOKENS) {
                throw new IllegalStateException("KV cache full at token " + tokenCount);
            }
            long baseIndex = (long) tokenCount * HIDDEN_DIM;
            for (int layer = 0; layer < NUM_LAYERS; layer++) {
                MemorySegment k = kLayers[layer];
                MemorySegment v = vLayers[layer];
                float kBase = (token * 0.001f) + (layer * 0.1f);
                float vBase = (token * 0.002f) - (layer * 0.1f);
                for (int d = 0; d < HIDDEN_DIM; d++) {
                    k.setAtIndex(ValueLayout.JAVA_FLOAT, baseIndex + d, kBase + d * 1e-4f);
                    v.setAtIndex(ValueLayout.JAVA_FLOAT, baseIndex + d, vBase + d * 1e-4f);
                }
            }
            tokenCount++;
        }

        float read(int layer, int tokenPos, int dim) {
            long idx = (long) tokenPos * HIDDEN_DIM + dim;
            return kLayers[layer].getAtIndex(ValueLayout.JAVA_FLOAT, idx)
                    + vLayers[layer].getAtIndex(ValueLayout.JAVA_FLOAT, idx);
        }

        @Override
        public void close() {
            arena.close();
        }
    }

    // =========================================================================
    // Benchmark Runners
    // =========================================================================
    public static void main(String[] args) {
        String mode = args.length > 0 ? args[0].toLowerCase() : "all";
        int seqChats = args.length > 1 ? Integer.parseInt(args[1]) : SEQUENTIAL_CHATS;
        int concChats = args.length > 1 ? Integer.parseInt(args[1]) : CONCURRENT_CHATS;

        System.out.printf("JDK %s | Per-cache size: %.2f MiB (12 layers x K/V x 2000 x 768 floats)%n",
                System.getProperty("java.version"),
                BYTES_PER_CACHE / (1024.0 * 1024.0));
        System.out.printf("Max JVM Heap (-Xmx): %.2f MiB%n%n",
                Runtime.getRuntime().maxMemory() / (1024.0 * 1024.0));

        switch (mode) {
            case "seq-a" ->
                runSequentialOnHeap(seqChats);
            case "seq-b" ->
                runSequentialOffHeap(seqChats);
            case "50-a" ->
                runConcurrentOnHeap(concChats);
            case "50-b" ->
                runConcurrentOffHeap(concChats);
            case "all" -> {
                runSequentialOnHeap(seqChats);
                runSequentialOffHeap(seqChats);
                runConcurrentOnHeap(concChats);
                runConcurrentOffHeap(concChats);
            }
            default -> {
                System.err.println("Usage: KVCacheBenchmark [seq-a | seq-b | 50-a | 50-b | all] [chatCount]");
                System.exit(1);
            }
        }
    }

    static void runSequentialOnHeap(int chats) {
        GcSnapshot before = GcSnapshot.capture();
        long start = System.nanoTime();
        double checksum = 0.0;

        for (int c = 0; c < chats; c++) {
            OnHeapKVCache cache = new OnHeapKVCache();
            for (int t = 0; t < MAX_TOKENS; t++) {
                cache.put(t);
            }
            checksum += cache.read(NUM_LAYERS - 1, MAX_TOKENS - 1, HIDDEN_DIM - 1);
        }

        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        GcSnapshot after = GcSnapshot.capture();
        printReport("Version A (On-Heap)  - " + chats + " sequential chats", elapsedMs, before, after, checksum);
    }

    static void runSequentialOffHeap(int chats) {
        GcSnapshot before = GcSnapshot.capture();
        long start = System.nanoTime();
        double checksum = 0.0;

        for (int c = 0; c < chats; c++) {
            try (OffHeapKVCache cache = new OffHeapKVCache()) {
                for (int t = 0; t < MAX_TOKENS; t++) {
                    cache.put(t);
                }
                checksum += cache.read(NUM_LAYERS - 1, MAX_TOKENS - 1, HIDDEN_DIM - 1);
            }
        }

        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        GcSnapshot after = GcSnapshot.capture();
        printReport("Version B (Off-Heap) - " + chats + " sequential chats", elapsedMs, before, after, checksum);
    }

    static void runConcurrentOnHeap(int chats) {
        GcSnapshot before = GcSnapshot.capture();
        long start = System.nanoTime();
        double checksum = 0.0;

        OnHeapKVCache[] active = new OnHeapKVCache[chats];
        int allocated = 0;
        try {
            for (int c = 0; c < chats; c++) {
                active[c] = new OnHeapKVCache();
                allocated++;
            }
            for (int t = 0; t < MAX_TOKENS; t++) {
                for (int c = 0; c < chats; c++) {
                    active[c].put(t);
                }
            }
            for (int c = 0; c < chats; c++) {
                checksum += active[c].read(NUM_LAYERS - 1, MAX_TOKENS - 1, HIDDEN_DIM - 1);
            }
        } catch (OutOfMemoryError oom) {
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            GcSnapshot after = GcSnapshot.capture();
            System.err.printf("Version A (On-Heap) OOM after %d/%d chats (%.2f MiB live). Re-run with -Xmx10g to fit 50 chats on heap.%n",
                    allocated, chats, (allocated * BYTES_PER_CACHE) / (1024.0 * 1024.0));
            printReport("Version A (On-Heap)  - FAILED OOM at " + allocated + "/" + chats + " chats", elapsedMs, before, after, checksum);
            return;
        }

        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        GcSnapshot after = GcSnapshot.capture();
        printReport("Version A (On-Heap)  - " + chats + " concurrent chats", elapsedMs, before, after, checksum);
    }

    static void runConcurrentOffHeap(int chats) {
        GcSnapshot before = GcSnapshot.capture();
        long start = System.nanoTime();
        double checksum = 0.0;

        OffHeapKVCache[] active = new OffHeapKVCache[chats];
        try {
            for (int c = 0; c < chats; c++) {
                active[c] = new OffHeapKVCache();
            }
            for (int t = 0; t < MAX_TOKENS; t++) {
                for (int c = 0; c < chats; c++) {
                    active[c].put(t);
                }
            }
            for (int c = 0; c < chats; c++) {
                checksum += active[c].read(NUM_LAYERS - 1, MAX_TOKENS - 1, HIDDEN_DIM - 1);
            }
        } finally {
            for (int c = 0; c < chats; c++) {
                if (active[c] != null) {
                    active[c].close();
                }
            }
        }

        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        GcSnapshot after = GcSnapshot.capture();
        printReport("Version B (Off-Heap) - " + chats + " concurrent chats", elapsedMs, before, after, checksum);
    }

    static void printReport(String label, long elapsedMs, GcSnapshot before, GcSnapshot after, double checksum) {
        long gcCount = after.count - before.count;
        long gcTimeMs = after.timeMs - before.timeMs;
        double heapUsedMiB = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024.0 * 1024.0);
        System.out.printf("=== %s ===%n", label);
        System.out.printf("  Elapsed : %d ms%n", elapsedMs);
        System.out.printf("  GC Runs : %d (total pause: %d ms)%n", gcCount, gcTimeMs);
        System.out.printf("  HeapNow : %.2f MiB%n", heapUsedMiB);
        System.out.printf("  Checksum: %.4f%n%n", checksum);
    }

    record GcSnapshot(long count, long timeMs) {

        static GcSnapshot capture() {
            List<GarbageCollectorMXBean> beans = ManagementFactory.getGarbageCollectorMXBeans();
            long count = 0;
            long timeMs = 0;
            for (GarbageCollectorMXBean bean : beans) {
                long c = bean.getCollectionCount();
                long t = bean.getCollectionTime();
                if (c > 0) {
                    count += c;
                }
                if (t > 0) {
                    timeMs += t;
                }
            }
            return new GcSnapshot(count, timeMs);
        }
    }
}
