package com.example.texttosql.ai;

import com.example.texttosql.dto.ai.DraftInput;
import com.example.texttosql.dto.ai.QueryIntent;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.converter.StructuredOutputConverter;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Shared strict JSON boundary for both model calls. No conversation history is retained. */
final class StructuredModelClient<T> implements StructuredOutputConverter<T> {
    private static final Set<String> STATUSES =
            Set.of("RESOLVED", "CLARIFY", "FORBIDDEN", "UNSUPPORTED", "UNSAFE");
    private static final JsonMapper JSON =
            JsonMapper.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .enable(
                            DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                            DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                    .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                    .withCoercionConfig(
                            LogicalType.Textual,
                            c ->
                                    c.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                                            .setCoercion(
                                                    CoercionInputShape.Float, CoercionAction.Fail)
                                            .setCoercion(
                                                    CoercionInputShape.Boolean,
                                                    CoercionAction.Fail))
                    .build();

    private final ChatClient client;
    private final Class<T> type;
    private final String format;

    StructuredModelClient(
            ChatClient.Builder builder, String instructions, Class<T> type, String format) {
        this.client = builder.defaultSystem(instructions).build();
        this.type = type;
        this.format = format;
    }

    T request(DraftInput input) {
        var answer =
                client.prompt()
                        .user(
                                u ->
                                        u.text("Question: {q}\nCatalog: {data}\nAttempt: {attempt}")
                                                .param("q", input.question())
                                                .param("data", input.contextJson())
                                                .param("attempt", input.attempt().name()))
                        .call()
                        .entity(this);
        if (answer == null) throw new IllegalStateException("Empty structured model response.");
        return answer;
    }

    @Override
    public String getFormat() {
        return format;
    }

    @Override
    public T convert(String raw) {
        try {
            var tree = JSON.readTree(raw);
            if (!tree.isObject()) throw new IllegalArgumentException();
            if (type == QueryIntent.class) {
                if (!STATUSES.contains(tree.path("status").asString(""))) {
                    throw new IllegalArgumentException();
                }
                // LocalDate otherwise accepts integer arrays in addition to ISO strings.
                for (var name : List.of("from", "until", "asOf")) {
                    if (tree.hasNonNull(name) && !tree.get(name).isString()) {
                        throw new IllegalArgumentException();
                    }
                }
            }
            return Objects.requireNonNull(JSON.treeToValue(tree, type));
        } catch (RuntimeException malformed) {
            // A provider can echo private input or tokens in malformed JSON. Discard the cause.
            throw new IllegalStateException("Invalid structured model response.");
        }
    }
}
