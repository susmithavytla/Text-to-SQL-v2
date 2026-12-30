package com.example.texttosql.demo;

import com.example.texttosql.ai.IntentModel;
import com.example.texttosql.dto.ai.DraftInput;
import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.security.UserScope;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Offline demonstrations replay fixed model outputs. They still pass through all query checks. */
@Component
@ConditionalOnProperty(name = "app.model", havingValue = "offline")
public final class OfflineSqlModel implements IntentModel {
    private record Recording(
            String sample,
            String role,
            String question,
            QueryIntent previousIntent,
            QueryIntent intent) {}

    // An identical phrase may refer to different reports, even for one role in one catalog.
    private record Key(String sample, String role, String question, QueryIntent previousIntent) {
        Key {
            question = question.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        }
    }

    private final JsonMapper json;
    private final QueryIntent unsupported;
    private final Map<Key, Recording> recordings = new LinkedHashMap<>();
    private final BundledCatalogs samples;

    OfflineSqlModel(JsonMapper json) {
        this.json = json;
        unsupported = json.convertValue(Map.of("status", "UNSUPPORTED"), QueryIntent.class);
        for (var entry : read("recordings.json", Recording[].class)) {
            var key =
                    new Key(entry.sample(), entry.role(), entry.question(), entry.previousIntent());
            if (recordings.putIfAbsent(key, entry) != null
                    || (entry.previousIntent() != null
                            && !"RESOLVED".equals(entry.previousIntent().status()))
                    || entry.intent() == null) {
                throw new IllegalStateException("Invalid or duplicate offline recording");
            }
        }
        samples = new BundledCatalogs(json, recordings.keySet().stream().map(Key::sample));
    }

    @Override
    public QueryIntent interpret(DraftInput input) {
        var entry = lookup(input);
        return entry == null ? unsupported : entry.intent();
    }

    public String sample(DomainCatalog active) {
        return samples.match(active);
    }

    public List<String> examples(DomainCatalog active, UserScope scope) {
        return matchingExamples(active, scope, null);
    }

    public List<String> followUpExamples(
            DomainCatalog active, UserScope scope, QueryIntent previous) {
        return previous == null ? List.of() : matchingExamples(active, scope, previous);
    }

    private List<String> matchingExamples(
            DomainCatalog active, UserScope scope, QueryIntent previous) {
        if (!active.domain().id().equals(scope.domainId())) return List.of();
        String name = sample(active);
        return recordings.values().stream()
                .filter(
                        e ->
                                e.sample().equals(name)
                                        && e.role().equals(scope.role())
                                        && Objects.equals(previous, e.previousIntent())
                                        && "RESOLVED".equals(e.intent().status()))
                .map(Recording::question)
                .toList();
    }

    private Recording lookup(DraftInput input) {
        var context = json.readTree(input.contextJson());
        QueryIntent previous = null;
        if (context.has("previousIntent")) {
            var node = context.get("previousIntent");
            if (!node.isObject()) return null;
            previous = json.treeToValue(node, QueryIntent.class);
        }
        return recordings.get(
                new Key(
                        context.path("sample").asString(""),
                        context.path("role").asString(""),
                        input.question(),
                        previous));
    }

    private <T> T read(String path, Class<T> type) {
        try (var in = new ClassPathResource(path).getInputStream()) {
            return json.readValue(in, type);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not load bundled offline examples", e);
        }
    }
}
