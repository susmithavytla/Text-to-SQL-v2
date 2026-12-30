package com.example.texttosql.demo;

import com.example.texttosql.entity.DomainCatalog;

import org.springframework.core.io.ClassPathResource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

/** Match server-owned reports and recordings to the exact catalog they were reviewed against. */
public final class BundledCatalogs {
    private final JsonMapper json;
    private final Map<JsonNode, String> names = new HashMap<>();

    public BundledCatalogs(JsonMapper json, Stream<String> samples) {
        this.json = json;
        for (String name : samples.distinct().toList()) {
            if (!name.matches("[A-Za-z0-9_-]+"))
                throw new IllegalStateException("Invalid sample name");
            var resource = new ClassPathResource("static/samples/" + name + ".json");
            try (var in = resource.getInputStream()) {
                var catalog = json.readValue(in, DomainCatalog.class);
                if (names.putIfAbsent(snapshot(catalog), name) != null)
                    throw new IllegalStateException("Ambiguous catalog sample");
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot read catalog sample", e);
            }
        }
    }

    public String match(DomainCatalog active) {
        return names.getOrDefault(snapshot(active), "");
    }

    private JsonNode snapshot(DomainCatalog active) {
        // Republishing an identical catalog or lowering the enforced cap leaves its meaning intact.
        ObjectNode tree = (ObjectNode) json.valueToTree(active);
        tree.remove("version");
        ((ObjectNode) tree.get("security")).remove("maximumRows");
        return tree;
    }
}
