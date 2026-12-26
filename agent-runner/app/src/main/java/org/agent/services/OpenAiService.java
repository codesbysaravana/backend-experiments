package org.agent.services;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.agent.Config;

public class OpenAiService {
    private final HttpClient client;
    private final ObjectMapper mapper;
    private final String apiKey;
    private final String baseUrl;
    private final String model;

    public OpenAiService(ObjectMapper mapper) {
        this.mapper = mapper;

        String key = Config.get("OPENAI_API_KEY");
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("OPENAI_API_KEY must be set");
        }
        this.apiKey = key;

        String configuredBaseUrl = Config.get("AI_BASE_URL");
        this.baseUrl = configuredBaseUrl == null || configuredBaseUrl.isBlank()
                ? "https://api.openai.com/v1"
                : configuredBaseUrl.replaceAll("/+$", "");

        String configuredModel = Config.get("AI_MODEL");
        this.model = configuredModel == null || configuredModel.isBlank()
                ? "gpt-4o-mini"
                : configuredModel;

        this.client = HttpClient.newHttpClient();
    }

    public CompletableFuture<String> complete(String prompt) throws JsonProcessingException {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Prompt must not be blank");
        }

        String requestBody = mapper.writeValueAsString(new OpenAiApiRequest(model, prompt));
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/responses"))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> {
                    if (response.statusCode() < 200 || response.statusCode() >= 300) {
                        throw new CompletionException(new IllegalStateException(
                                "OpenAI API returned HTTP " + response.statusCode()));
                    }

                    try {
                        OpenAiApiResponse apiResponse =
                                mapper.readValue(response.body(), OpenAiApiResponse.class);
                        if (apiResponse == null) {
                            throw new IllegalStateException("OpenAI API returned an empty response");
                        }
                        
                        return apiResponse.outputText();
                    } catch (JsonProcessingException e) {
                        throw new CompletionException("OpenAI API returned invalid JSON", e);
                    }
                });
    }

    private record OpenAiApiRequest(String model, String input) {}
}
