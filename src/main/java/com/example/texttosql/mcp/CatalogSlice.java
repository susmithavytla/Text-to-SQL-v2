package com.example.texttosql.mcp;

import tools.jackson.databind.JsonNode;
import java.util.*;
import java.util.stream.Collectors;

/** Operates only on the already screened role projection. No JDBC or unrestricted catalog handle. */
final class CatalogSlice {
    private final JsonNode catalog;
    private final Map<String,JsonNode> tables = new LinkedHashMap<>();

    CatalogSlice(JsonNode catalog) {
        this.catalog = catalog;
        for (var t : catalog.path("tables")) tables.put(t.path("name").asString(), t);
    }

    Map<String,JsonNode> header() {
        var result = new LinkedHashMap<String,JsonNode>();
        for (String key : List.of("today","mode","maximumRows","previousIntent"))
            if (catalog.has(key)) result.put(key,catalog.get(key));
        return result;
    }

    Object select(String tool, Map<String,Object> args) {
        if (args.size()!=1) throw new IllegalArgumentException();
        if ("searchMetadata".equals(tool) && args.get("query") instanceof String query
                && !query.isBlank() && query.length()<=160) return search(query);
        if ("getMetadata".equals(tool) && args.get("tables") instanceof List<?> requested
                && !requested.isEmpty() && requested.size()<=4) {
            var selected = new LinkedHashSet<String>();
            for (var item : requested) {
                if (!(item instanceof String key) || !tables.containsKey(key) || !selected.add(key))
                    throw new IllegalArgumentException();
            }
            return details(selected);
        }
        throw new IllegalArgumentException();
    }

    private static Set<String> words(String text) {
        return Arrays.stream(text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+"))
                .filter(word -> !word.isBlank()).collect(Collectors.toSet());
    }

    private static int score(Set<String> terms, JsonNode item, String... keys) {
        var matches = new HashSet<String>();
        for (String key : keys) if (item.has(key)) matches.addAll(words(item.get(key).toString()));
        matches.retainAll(terms);
        return matches.size();
    }

    private List<Map<String,Object>> search(String query) {
        var terms = words(query);
        var scores = new LinkedHashMap<String,Integer>();
        for (var entry : tables.entrySet()) {
            var table = entry.getValue();
            int rank = 4*score(terms,table,"name","synonyms") + score(terms,table,"description");
            int fields = 0;
            for (var col : table.path("columns"))
                if (!col.path("sensitive").asBoolean(false))
                    fields = Math.max(fields,score(terms,col,"name","description","values"));
            for (var rule : catalog.path("businessDefinitions"))
                if (entry.getKey().equals(rule.path("table").asString("")))
                    rank += 3*score(terms,rule,"id","term","synonyms") + score(terms,rule,"definition");
            if (rank+fields>0) scores.put(entry.getKey(),rank+fields);
        }
        return scores.entrySet().stream().sorted(Map.Entry.<String,Integer>comparingByValue().reversed())
                .limit(5).map(e -> Map.<String,Object>of("name",e.getKey(),
                        "description",tables.get(e.getKey()).path("description").asString(""))).toList();
    }

    private Map<String,Object> details(Set<String> selected) {
        var result = new LinkedHashMap<String,Object>();
        result.put("tables",selected.stream().map(tables::get).toList());
        var joins = new ArrayList<JsonNode>();
        var adjacent = new LinkedHashSet<String>();
        for (var edge : catalog.path("relationships")) {
            String a = edge.path("fromTable").asString(), b = edge.path("toTable").asString();
            if (selected.contains(a) && selected.contains(b)) joins.add(edge);
            else if (selected.contains(a)) adjacent.add(b);
            else if (selected.contains(b)) adjacent.add(a);
        }
        result.put("relationships",joins);
        result.put("relatedTables",adjacent);
        var rules = new ArrayList<JsonNode>();
        var ids = new HashSet<String>();
        for (var rule : catalog.path("businessDefinitions"))
            if (selected.contains(rule.path("table").asString(""))) {
                rules.add(rule);
                ids.add(rule.path("id").asString());
            }
        for (var rule : catalog.path("businessDefinitions"))
            if (!rule.hasNonNull("table"))
                for (var choice : rule.path("choices"))
                    if (ids.contains(choice.asString())) { rules.add(rule); break; }
        result.put("businessDefinitions",rules);
        var groups = new ArrayList<String>();
        for (var g : catalog.path("allowedGroupings")) {
            String key = g.asString();
            if (!key.contains(".") || selected.stream().anyMatch(t -> key.startsWith(t+"."))) groups.add(key);
        }
        result.put("allowedGroupings",groups);
        return result;
    }
}
