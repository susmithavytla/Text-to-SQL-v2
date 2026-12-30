package com.example.texttosql.ai;

import com.google.genai.Client;
import com.google.genai.types.ClientOptions;
import com.google.genai.types.HttpOptions;
import okhttp3.*;
import okio.Buffer;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.google.genai.*;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.cloud.client.circuitbreaker.CircuitBreaker;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.http.*;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.RestClient;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/** The SDK owns serialization. All network I/O uses the same bounded provider circuit. */
public record NativeProvider(ChatModel model, Function<List<ToolCallback>, ChatOptions> discovery,
                             ChatOptions answer, AutoCloseable resource) implements AutoCloseable {
    public enum Kind { COMPATIBLE, OPENAI, GEMINI, OLLAMA }

    public static NativeProvider create(Kind kind, String name, String key, String url,
                                        Duration timeout, CircuitBreaker breaker, String fallbackName) {
        var fallback = kind == Kind.GEMINI ? GeminiFallback.configure(name, fallbackName) : null;
        return create(kind, name, key, url, timeout, new ProviderHttp(timeout, breaker, fallback));
    }

    static NativeProvider create(Kind kind, String name, String key, String url,
                                 Duration timeout, ProviderHttp http) {
        if (!name.matches("[a-zA-Z0-9_][a-zA-Z0-9_.:/-]{0,159}") || name.contains(".."))
            throw new IllegalArgumentException("Invalid MODEL_NAME.");
        if (kind != Kind.OLLAMA && (key.isBlank() || key.chars().anyMatch(c -> c < 33 || c > 126)))
            throw new IllegalArgumentException("Set MODEL_KEY for the selected cloud provider.");
        var once = new RetryTemplate(RetryPolicy.builder().maxRetries(0).build());
        return switch (kind) {
            case OPENAI -> {
                var model = OpenAiChatModel.builder()
                        .options(OpenAiChatOptions.builder().model(name).apiKey(key)
                                .baseUrl("https://api.openai.com/v1").timeout(timeout)
                                .maxRetries(0).maxCompletionTokens(2048).build())
                        .httpClientBuilderCustomizer(b -> b.interceptor(cloud(kind, http, timeout, key)))
                        .build();
                yield new NativeProvider(model,
                        tools -> OpenAiChatOptions.builder().model(name).parallelToolCalls(false)
                                .toolCallbacks(tools).build(),
                        OpenAiChatOptions.builder().model(name).responseFormat(
                                OpenAiChatModel.ResponseFormat.builder()
                                        .type(OpenAiChatModel.ResponseFormat.Type.JSON_OBJECT).build()).build(),
                        () -> {});
            }
            case GEMINI -> {
                var transport = new OkHttpClient.Builder().followRedirects(false)
                        .retryOnConnectionFailure(false).addInterceptor(cloud(kind, http, timeout, key)).build();
                // The Developer API publishes rolling model aliases only on v1beta.
                var client = Client.builder().apiKey(key)
                        .httpOptions(HttpOptions.builder().apiVersion("v1beta").build())
                        .clientOptions(ClientOptions.builder().customHttpClient(transport).build()).build();
                var model = GoogleGenAiChatModel.builder().genAiClient(client).retryTemplate(once)
                        .options(GoogleGenAiChatOptions.builder().model(name).maxOutputTokens(2048).build()).build();
                yield new NativeProvider(model,
                        tools -> GoogleGenAiChatOptions.builder().model(name).toolCallbacks(tools).build(),
                        GoogleGenAiChatOptions.builder().model(name).responseMimeType("application/json").build(),
                        client::close);
            }
            case OLLAMA -> {
                URI base = localBase(url);
                var rest = RestClient.builder().requestInterceptor((request, bytes, execution) -> {
                    if (request.getMethod() != HttpMethod.POST || !base.resolve("/api/chat").equals(request.getURI()))
                        throw new IllegalStateException("Unexpected local model endpoint.");
                    byte[] data = http.exchange(post(request.getURI(), bytes, timeout).build());
                    return new ClientHttpResponse() {
                        public HttpStatusCode getStatusCode() { return HttpStatus.OK; }
                        public String getStatusText() { return "OK"; }
                        public InputStream getBody() { return new ByteArrayInputStream(data); }
                        public HttpHeaders getHeaders() {
                            var headers = new HttpHeaders();
                            headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
                            return headers;
                        }
                        public void close() {}
                    };
                });
                var api = OllamaApi.builder().baseUrl(base.toString()).restClientBuilder(rest).build();
                var model = OllamaChatModel.builder().ollamaApi(api).retryTemplate(once)
                        .options(OllamaChatOptions.builder().model(name).numPredict(2048).build()).build();
                yield new NativeProvider(model,
                        tools -> OllamaChatOptions.builder().model(name).toolCallbacks(tools).build(),
                        OllamaChatOptions.builder().model(name).format("json").build(), () -> {});
            }
            default -> throw new IllegalArgumentException("Expected a native provider.");
        };
    }

    private static URI localBase(String url) {
        URI uri = URI.create(url.isBlank() ? "http://127.0.0.1:11434" : url);
        if (!"http".equals(uri.getScheme()) || uri.getHost() == null
                || !Set.of("localhost", "127.0.0.1", "[::1]", "host.docker.internal", "ollama").contains(uri.getHost())
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || uri.getPort() < 1 || uri.getPort() > 65535
                || !Set.of("", "/", "/v1/chat/completions").contains(uri.getRawPath()))
            throw new IllegalArgumentException("Use a local HTTP model URL with a port.");
        return URI.create("http://" + uri.getRawAuthority());
    }

    private static HttpRequest.Builder post(URI uri, byte[] bytes, Duration timeout) {
        return HttpRequest.newBuilder(uri).timeout(timeout).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes));
    }

    private static Interceptor cloud(Kind kind, ProviderHttp http, Duration timeout, String key) {
        return chain -> {
            var request = chain.request();
            URI uri = request.url().uri();
            boolean openAi = kind == Kind.OPENAI;
            boolean allowed = openAi ? uri.toString().equals("https://api.openai.com/v1/chat/completions")
                    : uri.toString().matches("https://generativelanguage[.]googleapis[.]com/v1(beta)?/models/[a-zA-Z0-9_.-]+:generateContent");
            if (!allowed || !"POST".equals(request.method()) || request.body() == null)
                throw new IllegalStateException("Unexpected cloud model endpoint.");
            var data = new Buffer();
            request.body().writeTo(data);
            var outbound = post(uri, data.readByteArray(), timeout);
            if (openAi) outbound.header("Authorization", "Bearer " + key);
            else outbound.header("x-goog-api-key", key);
            var bytes = http.exchange(outbound.build());
            return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").header("Content-Type","application/json")
                    .body(ResponseBody.create(bytes, okhttp3.MediaType.get("application/json"))).build();
        };
    }

    @Override public void close() throws Exception { resource.close(); }
}
