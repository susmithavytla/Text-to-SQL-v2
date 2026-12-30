package com.example.texttosql.ai;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Optional, single-question Spring AI adapter. The caller must screen the question first. */
public final class QuestionEmbeddingModel implements EmbeddingModel {
    private static final Set<String> LOCAL =
            Set.of("127.0.0.1", "localhost", "[::1]", "host.docker.internal", "ollama");
    private static final Duration DEADLINE = Duration.ofSeconds(3);
    private static final int MAX_DIMENSIONS = 8192;
    private final JsonMapper mapper;
    private final HttpClient http;
    private final URI endpoint;
    private final String name;
    private final String key;

    public QuestionEmbeddingModel(JsonMapper mapper, String url, String name, String key) {
        try {
            endpoint = URI.create(url);
        } catch (IllegalArgumentException malformed) {
            throw new IllegalArgumentException("Invalid embeddings endpoint.");
        }
        boolean local = endpoint.getHost() != null && LOCAL.contains(endpoint.getHost());
        if (endpoint.getHost() == null
                || endpoint.getRawUserInfo() != null
                || endpoint.getRawQuery() != null
                || endpoint.getRawFragment() != null
                || !endpoint.getRawPath().endsWith("/v1/embeddings")
                || !("https".equals(endpoint.getScheme())
                        || (local && "http".equals(endpoint.getScheme())))
                || name.isBlank()
                || (!local && key.isBlank())
                || key.chars().anyMatch(c -> c < 33 || c > 126)) {
            throw new IllegalArgumentException(
                    "Configure an embedding model, a trusted embeddings URL and a remote API key.");
        }
        this.mapper = mapper;
        this.name = name;
        this.key = key;
        this.http =
                HttpClient.newBuilder()
                        .connectTimeout(DEADLINE)
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    @Override
    public float[] embed(Document document) {
        // Never add document metadata to a question sent to the provider.
        return embed(document.getText());
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest input) {
        var texts = input.getInstructions();
        if (texts.size() != 1 || texts.get(0).isBlank() || texts.get(0).length() > 500)
            throw new IllegalArgumentException(
                    "Expected a single question of 1 to 500 characters.");
        var body = Map.of("model", name, "input", texts.get(0));
        var request =
                HttpRequest.newBuilder(endpoint)
                        .timeout(DEADLINE)
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .POST(
                                HttpRequest.BodyPublishers.ofByteArray(
                                        mapper.writeValueAsBytes(body)));
        if (!key.isBlank()) request.header("Authorization", "Bearer " + key);

        var pending = http.sendAsync(request.build(), info -> new LimitedBody());
        try {
            var response = pending.get(DEADLINE.toMillis(), TimeUnit.MILLISECONDS);
            if (response.statusCode() != 200) throw unavailable();
            float[] vector = vector(response.body());
            return new EmbeddingResponse(List.of(new Embedding(vector, 0)));
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (TimeoutException | ExecutionException | JacksonException failed) {
            // Provider errors and parser diagnostics may contain the input or credentials.
            throw unavailable();
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
    }

    private float[] vector(byte[] body) {
        var root = mapper.readTree(body);
        if (root == null || root.has("error")) throw unavailable();
        var data = root.path("data");
        if (!data.isArray() || data.size() != 1) throw unavailable();
        var item = data.get(0);
        var index = item.get("index");
        if (index != null && (!index.isInt() || index.intValue() != 0)) throw unavailable();
        var values = item.path("embedding");
        if (!values.isArray() || values.isEmpty() || values.size() > MAX_DIMENSIONS)
            throw unavailable();
        float[] vector = new float[values.size()];
        boolean nonzero = false;
        for (int i = 0; i < vector.length; i++) {
            var value = values.get(i);
            if (!value.isNumber()) throw unavailable();
            vector[i] = value.floatValue();
            if (!Float.isFinite(vector[i])) throw unavailable();
            nonzero |= vector[i] != 0;
        }
        if (!nonzero) throw unavailable();
        return vector;
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("No usable question embedding was returned.");
    }
}
