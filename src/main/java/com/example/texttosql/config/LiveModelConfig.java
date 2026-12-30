package com.example.texttosql.config;

import com.example.texttosql.ai.ChatCompletionsModel;
import com.example.texttosql.mcp.MetadataMcp;
import com.example.texttosql.ai.IntentModel;
import com.example.texttosql.ai.NativeProvider;
import com.example.texttosql.ai.NativeIntentModel;
import java.util.function.Function;
import com.example.texttosql.ai.SpringAiIntentModel;
import com.example.texttosql.exception.ModelNotConfiguredException;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.circuitbreaker.retry.FrameworkRetryCircuitBreaker;
import org.springframework.cloud.circuitbreaker.retry.FrameworkRetryConfigBuilder;
import org.springframework.cloud.client.circuitbreaker.CircuitBreaker;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.util.Assert;
import org.springframework.web.client.ResourceAccessException;

import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;

/** Select one provider at startup. Discovery and final intent share one connection pool and circuit. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.model", havingValue = "live", matchIfMissing = true)
public class LiveModelConfig {
    private static void validateTimeout(int timeoutMs) {
        Assert.isTrue(timeoutMs > 0 && timeoutMs <= 60_000, "MODEL_TIMEOUT_MS must be 1 to 60000.");
    }

    @Bean
    CircuitBreaker llmCircuitBreaker(
            @Value("${app.resilience.max-retries:1}") int retries,
            @Value("${app.resilience.retry-delay-ms:1000}") int delayMs,
            @Value("${app.resilience.open-seconds:30}") int openSeconds) {
        Assert.isTrue(retries >= 0 && retries <= 3, "MODEL_MAX_RETRIES must be 0 to 3.");
        Assert.isTrue(delayMs > 0 && delayMs <= 10000, "MODEL_RETRY_DELAY_MS must be 1 to 10000.");
        Assert.isTrue(
                openSeconds > 0 && openSeconds <= 3600, "MODEL_OPEN_SECONDS must be 1 to 3600.");
        var retry =
                RetryPolicy.builder()
                        .includes(ResourceAccessException.class)
                        .maxRetries(retries)
                        .delay(Duration.ofMillis(delayMs))
                        .build();
        var cooldown = Duration.ofSeconds(openSeconds);
        var config =
                new FrameworkRetryConfigBuilder("llm")
                        .retryPolicy(retry)
                        .openTimeout(cooldown)
                        // Spring's shorter default reset would otherwise end the cooldown early.
                        .resetTimeout(cooldown.multipliedBy(2))
                        .build();
        return new FrameworkRetryCircuitBreaker("llm", config);
    }

    record Backend(ChatModel model, Function<MetadataMcp, IntentModel> intents,
                   AutoCloseable resource) implements AutoCloseable {
        @Override public void close() throws Exception { resource.close(); }
    }

    @Bean
    Backend backend(JsonMapper mapper,
            @Value("${app.llm.provider:COMPATIBLE}") String selection,
            @Value("${app.model-url:}") String url,
            @Value("${app.model-name:}") String name,
            @Value("${app.gemini.fallback-model:}") String fallbackName,
            @Value("${app.model-key:}") String key,
            @Value("${app.resilience.timeout-ms:10000}") int timeoutMs,
            CircuitBreaker breaker) {
        var kind = NativeProvider.Kind.valueOf(selection.trim().toUpperCase(java.util.Locale.ROOT));
        validateTimeout(timeoutMs);
        if (kind == NativeProvider.Kind.COMPATIBLE) {
            var legacy = liveChatModel(mapper, url, name, key, timeoutMs, breaker);
            return new Backend(legacy, server -> liveIntentModel(legacy, server), () -> {});
        }
        var provider = NativeProvider.create(kind, name, key, url, Duration.ofMillis(timeoutMs), breaker, fallbackName);
        return new Backend(provider.model(), server -> new NativeIntentModel(provider, server), provider);
    }

    @Bean
    ChatModel selectedModel(Backend backend) {
        return backend.model();
    }

    ChatModel liveChatModel(JsonMapper mapper, String url, String name, String key,
                            int timeoutMs, CircuitBreaker llmCircuitBreaker) {
        validateTimeout(timeoutMs);
        if (url.isBlank() && name.isBlank()) {
            return prompt -> {
                throw new ModelNotConfiguredException();
            };
        }
        return new ChatCompletionsModel(
                mapper, url, name, key, Duration.ofMillis(timeoutMs), llmCircuitBreaker);
    }

    @Bean
    MetadataMcp metadataMcp() {
        return new MetadataMcp();
    }

    @Bean
    IntentModel selectedIntentModel(Backend backend, MetadataMcp server) {
        return backend.intents().apply(server);
    }

    public IntentModel liveIntentModel(ChatModel transport, MetadataMcp server) {
        return new SpringAiIntentModel(transport, server);
    }

}
