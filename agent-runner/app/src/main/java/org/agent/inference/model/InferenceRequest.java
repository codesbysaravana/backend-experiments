package org.agent.inference.model;

public record InferenceRequest(String id, int promptTokens, int outputTokens) {
    public InferenceRequest {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("id must not be blank");
        }
        if (promptTokens < 1) {
            throw new IllegalArgumentException("promptTokens must be at least 1");
        }
        if (outputTokens < 1) {
            throw new IllegalArgumentException("outputTokens must be at least 1");
        }
    }
}