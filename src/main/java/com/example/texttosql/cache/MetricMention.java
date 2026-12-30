package com.example.texttosql.cache;

import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.validation.QuestionText;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import java.util.regex.Pattern;

/**
 * A conservative equivalence check, not a language-to-SQL parser. The cache can substitute only one
 * unambiguous, visible metric name. The remainder of the question must be identical.
 */
record MetricMention(
        String metric, String operation, String table, String guard, String conceptText) {
    private static final Pattern WORDS = Pattern.compile("[\\p{L}\\p{M}]+(?: [\\p{L}\\p{M}]+)*");

    static MetricMention extract(JsonMapper json, String question, String authorizedContext) {
        var period = QuestionText.month(question);
        if (period != null) question = period.canonical();
        JsonNode context = json.readTree(authorizedContext);
        MetricMention found = null;
        for (var definition : context.path("businessDefinitions")) {
            List<String> names = new ArrayList<>();
            names.add(definition.path("term").asString(""));
            for (var synonym : definition.path("synonyms")) names.add(synonym.asString(""));
            for (String name : names) {
                if (name.isEmpty() || name.length() > question.length()) continue;
                var occurrence = words(name).matcher(question);
                if (!occurrence.find()) continue;
                String op = definition.path("aggregation").asString("");
                // Ambiguity, overlapping names, multi-metric questions or dual-purpose metrics
                // must go through the ordinary interpretation stage.
                if (found != null
                        || !"AGGREGATION".equals(definition.path("category").asString(""))
                        || !Set.of("COUNT", "SUM").contains(op)
                        || (names.size() < 2 && period == null)
                        || !WORDS.matcher(name).matches()
                        || !QuestionText.literals(name).isEmpty()
                        || hidesCategory(name, context, definition)) return null;
                String before = question.substring(0, occurrence.start());
                String after = question.substring(occurrence.end());
                if (occurrence.find()) return null;
                String metric = definition.path("id").asString("");
                String table = definition.path("table").asString("");
                if (metric.isBlank() || table.isBlank()) return null;
                // Hash separate parts, never a concatenated sentinel supplied by the user.
                var guard =
                        QueryPlanCache.digest(
                                json,
                                List.of(
                                        metric,
                                        op,
                                        table,
                                        before,
                                        after,
                                        QuestionText.literals(question)));
                found = new MetricMention(metric, op, table, guard, before + metric + after);
            }
        }
        // Even a catalog with no aliases can reuse the same question with an equivalent
        // calendar representation. No date or missing metric is inferred by this rule.
        if (found == null && period != null)
            return new MetricMention(
                    "", "", "", QueryPlanCache.digest(json, List.of("period", question)), question);
        return found;
    }

    private static Pattern words(String phrase) {
        return Pattern.compile(
                "(?<![\\p{L}\\p{M}\\p{N}_])" + Pattern.quote(phrase) + "(?![\\p{L}\\p{M}\\p{N}_])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    // A label cannot consume a real filter value unless the definition itself requires it.
    private static boolean hidesCategory(String name, JsonNode context, JsonNode definition) {
        for (var table : context.path("tables")) {
            for (var column : table.path("columns")) {
                for (var value : column.path("values")) {
                    String category = value.asString("");
                    if (category.isBlank()
                            || !words(category.replace('_', ' ')).matcher(name).find()) continue;
                    boolean intrinsic = false;
                    for (var filter : definition.path("filters")) {
                        if (table.path("name").equals(definition.path("table"))
                                && filter.path("column").equals(column.path("name"))
                                && "EQ".equals(filter.path("op").asString(""))
                                && value.equals(filter.path("value"))) intrinsic = true;
                    }
                    if (!intrinsic) return true;
                }
            }
        }
        return false;
    }

    boolean describes(QueryIntent intent) {
        return "RESOLVED".equals(intent.status())
                && (metric.isEmpty()
                        ? Set.of("COUNT", "SUM").contains(intent.operation())
                                && intent.from() != null
                                && intent.until() != null
                        : metric.equals(intent.metric())
                                && operation.equals(intent.operation())
                                && table.equals(intent.table()))
                && intent.fields().isEmpty()
                && intent.groupBy().isEmpty()
                && intent.filters().isEmpty()
                && intent.joins().isEmpty()
                && intent.limit() == null
                && intent.sort() == null
                && intent.component() == null
                && intent.asOf() == null
                && intent.clarification() == null;
    }
}
