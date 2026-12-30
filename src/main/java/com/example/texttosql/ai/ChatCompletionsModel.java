package com.example.texttosql.ai;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.cloud.client.circuitbreaker.CircuitBreaker;

import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A single, non-streaming Spring AI adapter for the OpenAI-compatible chat completions protocol.
 */
public final class ChatCompletionsModel implements ChatModel {
    private static final Set<String> LOCAL =
            Set.of("127.0.0.1", "localhost", "[::1]", "host.docker.internal", "ollama");
    private final Duration deadline;
    private final JsonMapper mapper;
    private final ProviderHttp http;
    private static final URI GEMINI = URI.create(
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions");
    private final URI endpoint;
    private final String name;
    private final String key;

    public ChatCompletionsModel(
            JsonMapper mapper,
            String url,
            String name,
            String key,
            Duration deadline,
            CircuitBreaker breaker) {
        try {
            endpoint = URI.create(url);
        } catch (IllegalArgumentException malformed) {
            throw new IllegalArgumentException("Invalid chat completions endpoint.");
        }
        boolean local = endpoint.getHost() != null && LOCAL.contains(endpoint.getHost());
        if (endpoint.getHost() == null
                || endpoint.getUserInfo() != null
                || endpoint.getQuery() != null
                || endpoint.getFragment() != null
                || (!GEMINI.equals(endpoint) && !endpoint.getPath().endsWith("/v1/chat/completions"))
                || !("https".equals(endpoint.getScheme())
                        || (local && "http".equals(endpoint.getScheme())))
                || name.isBlank()
                || (!local && key.isBlank())
                || key.chars().anyMatch(c -> c < 33 || c > 126)) {
            throw new IllegalArgumentException(
                    "Configure a model name, a trusted chat completions URL and a remote API key.");
        }
        this.deadline = deadline;
        this.mapper = mapper;
        this.name = name;
        this.key = key;
        this.http = new ProviderHttp(deadline, breaker);
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        return call(prompt, null, null);
    }

    ChatResponse call(Prompt prompt, MetadataTurn turn, String question) {
        var messages = new ArrayList<Object>();
        messages.add(Map.of("role","system","content",prompt.getSystemMessage().getText()));
        messages.add(Map.of("role","user","content",prompt.getUserMessage().getText()));
        var body = new LinkedHashMap<String,Object>();
        body.put("model", name);
        body.put("stream", false);
        body.put("max_completion_tokens", 2048);
        // Gemini tool selection must remain unconstrained. StructuredModelClient
        // still strictly validates the final JSON and rejects unknown fields.
        boolean gemini = GEMINI.equals(endpoint);
        if (!gemini || turn == null) body.put("response_format",Map.of("type","json_object"));
        body.put("messages",messages);
        var instructions = messages.get(0);
        var user = messages.get(1);
        if (turn != null) {
            turn.offer(body);
            if (gemini) body.remove("parallel_tool_calls");
            turn.prepare(messages,question);
        }
        while (true) {
            var choice = complete(body);
            if (choice.at("/message/tool_calls").isArray()
                    && !choice.at("/message/tool_calls").isEmpty()) {
                if (turn == null) throw new IllegalStateException("Unexpected tool call.");
                turn.respond(choice, messages, gemini);
                if (!turn.discovering()) {
                    messages.set(0,instructions);
                    messages.set(1,user);
                }
                continue;
            }
            var content = choice.at("/message/content");
            if (!content.isString() || content.asString().isBlank()
                    || (choice.has("finish_reason")
                            && !"stop".equals(choice.path("finish_reason").asString(""))))
                throw new IllegalStateException("Incomplete chat completion.");
            return new ChatResponse(List.of(new Generation(new AssistantMessage(content.asString()))));
        }
    }

    private tools.jackson.databind.JsonNode complete(Map<String,Object> body) {
        var request =
                HttpRequest.newBuilder(endpoint)
                        .timeout(deadline)
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .POST(
                                HttpRequest.BodyPublishers.ofByteArray(
                                        mapper.writeValueAsBytes(body)));
        if (!key.isBlank()) request.header("Authorization", "Bearer " + key);

        byte[] result = http.exchange(request.build());
        try {
            return mapper.readTree(result).at("/choices/0");
        } catch (tools.jackson.core.JacksonException malformed) {
            throw new IllegalStateException("No usable response from the model.");
        }
    }

}
