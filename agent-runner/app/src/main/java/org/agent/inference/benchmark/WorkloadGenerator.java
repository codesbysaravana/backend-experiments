package org.agent.inference.benchmark;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.agent.inference.model.InferenceRequest;

public final class WorkloadGenerator {
    private WorkloadGenerator() {}

    public static List<InferenceRequest> mixedWorkload(int count, long seed) {
        Random random = new Random(seed);
        List<InferenceRequest> requests = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            boolean isLong = random.nextDouble() < 0.25;
            int promptTokens = isLong
                    ? 128 + random.nextInt(193) // 128..320
                    : 16 + random.nextInt(49);  // 16..64
            int outputTokens = isLong
                    ? 48 + random.nextInt(49)   // 48..96
                    : 4 + random.nextInt(13);   // 4..16
            requests.add(new InferenceRequest("req-" + i, promptTokens, outputTokens));
        }
        return requests;
    }

    public static List<InferenceRequest> uniformWorkload(
            int count, int promptTokens, int outputTokens) {
        List<InferenceRequest> requests = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            requests.add(new InferenceRequest("kv-req-" + i, promptTokens, outputTokens));
        }
        return requests;
    }
}
