package com.example.texttosql.service.question;

import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.entity.DomainCatalog.BusinessDefinition;
import com.example.texttosql.entity.DomainCatalog.Table;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.validation.QuestionText;

import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Reject contradictory evidence. These checks never select a metric or authorize a query. */
record QuestionEvidence(boolean metricNamed, boolean groupingNamed, boolean periodVerified) {
    private static final Pattern RELATIVE_MONTH =
            Pattern.compile("(?iu)\\b(?:last|previous|this|current)\\s+month\\b");
    private static final Pattern RANK = Pattern.compile("(?iu)\\b(top|bottom)\\s+(\\d{1,5})\\b");
    private static final Pattern AS_OF =
            Pattern.compile("(?iu)\\bas[ -]of\\s+(\\d{4}-\\d{2}-\\d{2})\\b");
    private static final Pattern SINGLE_DAY =
            Pattern.compile(
                    "(?iu)\\b(?:(?:on|for) (\\d{4}-\\d{2}-\\d{2})|today|yesterday|tomorrow)\\b");
    private static final Pattern COUNT_WORDS =
            Pattern.compile("(?iu)\\b(?:how many|number of|count of)\\b|^count\\b");
    private static final Pattern SUM_WORDS =
            Pattern.compile("(?iu)\\b(?:how much|sum of)\\b|^sum\\b");

    static boolean verify(String normalizedQuestion, QueryIntent intent, LocalDate today) {
        var rank = RANK.matcher(normalizedQuestion);
        if (rank.find()) {
            String direction = "top".equalsIgnoreCase(rank.group(1)) ? "DESC" : "ASC";
            if (!Integer.valueOf(rank.group(2)).equals(intent.limit())
                    || !direction.equals(intent.sort()) || rank.find()) throw Decision.invalidPlan();
        }
        var cutoff = AS_OF.matcher(normalizedQuestion);
        if (cutoff.find() && (!cutoff.group(1).equals(String.valueOf(intent.asOf())) || cutoff.find()))
            throw Decision.invalidPlan();
        var period = QuestionText.window(normalizedQuestion, today);
        if (period == null)
            return (intent.from() == null && intent.asOf() == null)
                    || AS_OF.matcher(normalizedQuestion).find();
        if (!period.from().equals(intent.from()) || !period.until().equals(intent.until()))
            throw Decision.invalidPlan();
        return true;
    }

    /** A term can corroborate a validated plan, but can never grant access or build SQL. */
    static QuestionEvidence assess(String text, QueryPlan plan, LocalDate today) {
        boolean period = verify(text, plan.intent, today);
        if (!plan.hasPeriod() && QuestionText.mentionsPeriod(text))
            throw Decision.clarify("Which date or date range should this report cover?");
        if (plan.intent.asOf() == null && !plan.dateFilters().isEmpty()) period = false;
        if (verifySingleDay(text, plan, today)) period = true;
        verifyOperation(text, plan);
        verifyGrouping(text, plan);
        verifyCategories(text, plan);
        var mentioned = new HashSet<String>();
        for (var rule : plan.catalog.businessDefinitions()) {
            if (rule.roles().contains(plan.role.role()) && names(text, rule))
                mentioned.add(rule.id());
        }
        for (var rule : plan.catalog.businessDefinitions()) {
            if (!mentioned.contains(rule.id())) continue;
            if ("AMBIGUITY".equals(rule.category())) {
                var choices = rule.choices().stream().filter(mentioned::contains).toList();
                if (choices.size() != 1 || !plan.rules.containsKey(choices.get(0)))
                    throw Decision.clarify(rule.clarification());
            }
            if (plan.aggregate && "AGGREGATION".equals(rule.category())
                    && !plan.rules.containsKey(rule.id())) {
                throw Decision.clarify("Which single metric should the report measure?");
            }
        }
        var table = plan.tables.get(plan.intent.table());
        boolean direct = plan.metric == null
                ? names(text, table.name(), table.synonyms()) : mentioned.contains(plan.metric.id());
        boolean grouping = plan.intent.groupBy().stream()
                .allMatch(field -> contains(text, field.substring(field.indexOf('.') + 1)));
        return new QuestionEvidence(direct, grouping, period);
    }

    /** A single requested day can be represented by an equality or a half-open date range. */
    private static boolean verifySingleDay(String text, QueryPlan plan, LocalDate today) {
        var day = SINGLE_DAY.matcher(text);
        if (!day.find() || plan.intent.asOf() != null) return false;
        var rest = text.substring(0, day.start()) + " " + text.substring(day.end());
        if (QuestionText.mentionsPeriod(rest)) return false;
        // A relative endpoint in "since yesterday" does not mean a single calendar day.
        if (day.group(1) == null
                && text.substring(0, day.start())
                        .matches("(?iu).*\\b(?:since|until|after|before|through|from|by|to) $"))
            return false;
        LocalDate expected;
        try {
            expected =
                    switch (day.group().toLowerCase(Locale.ROOT)) {
                        case "today" -> today;
                        case "yesterday" -> today.minusDays(1);
                        case "tomorrow" -> today.plusDays(1);
                        default -> LocalDate.parse(day.group(1));
                    };
        } catch (java.time.format.DateTimeParseException invalid) {
            throw Decision.clarify("Which valid calendar date should this report cover?");
        }
        boolean exact =
                plan.intent.from() != null
                        ? expected.equals(plan.intent.from())
                                && expected.plusDays(1).equals(plan.intent.until())
                        : plan.dateFilters().stream()
                                .anyMatch(
                                        f ->
                                                "EQ".equals(f.op())
                                                        && expected.toString().equals(f.value()));
        if (!exact) throw Decision.clarify("Should this report cover only " + expected + "?");
        return true;
    }

    // Use the role's complete grouping list. A dropped join may hide the requested dimension.
    private static void verifyGrouping(String text, QueryPlan plan) {
        if (!plan.aggregate) return;
        var labels = new HashMap<String, String>();
        for (String field : plan.role.allowedGroupings()) {
            if (!field.contains(".")) continue;
            String label = field.substring(field.indexOf('.') + 1);
            labels.merge(label, field, (a, b) -> "");
        }
        for (var entry : labels.entrySet()) {
            if (entry.getValue().isEmpty() || plan.intent.groupBy().contains(entry.getValue())) continue;
            String literal = Pattern.quote(entry.getKey()).replace("_", "\\E[_ ]\\Q");
            if (Pattern.compile("(?iu)(?<!sort )(?<!order )(?<!rank )\\bby " + literal + "\\b")
                    .matcher(text).find())
                throw Decision.clarify("Should the result be grouped by "
                        + entry.getKey().replace('_', ' ') + " or shown as one total?");
        }
    }

    // A single declared metric can permit either operation. Never silently switch between them.
    private static void verifyOperation(String text, QueryPlan plan) {
        if (!plan.aggregate || !"COUNT_OR_SUM".equals(plan.metric.aggregation())) return;
        boolean count = COUNT_WORDS.matcher(text).find();
        boolean sum = SUM_WORDS.matcher(text).find()
                || (!count && contains(text, "total") && contains(text, plan.metric.valueColumn()));
        if ((count && !"COUNT".equals(plan.intent.operation()))
                || (sum && !"SUM".equals(plan.intent.operation()))) {
            throw Decision.clarify("Do you want a count of records or the sum of their values?");
        }
    }

    private static boolean names(String text, BusinessDefinition rule) {
        return names(text, rule.term(), rule.synonyms());
    }

    private static boolean names(String text, String name, List<String> synonyms) {
        return contains(text, name) || synonyms.stream().anyMatch(word -> contains(text, word));
    }

    private static boolean contains(String text, String name) {
        String literal = Pattern.quote(name).replace("_", "\\E[_ ]\\Q");
        return Pattern.compile("(?iu)(?<![\\p{L}\\p{N}_])" + literal + "(?![\\p{L}\\p{N}_])")
                .matcher(text)
                .find();
    }

    /**
     * Check declared categories on aggregates and on the main table of a detail request. Joined
     * detail fields can describe relationships rather than literal category filters.
     */
    private static void verifyCategories(String question, QueryPlan plan) {
        if (!plan.aggregate && !"DETAIL".equals(plan.intent.operation())) return;
        var text = categoryText(question).toLowerCase(Locale.ROOT);
        var tables =
                plan.aggregate
                        ? plan.tables.values()
                        : List.of(plan.tables.get(plan.intent.table()));
        verifyCategories(text, plan, tables);

        // A model can drop an entire parent join and its category, even on the first question.
        // Preserve the selected-table check above if a label also occurs on another parent.
        if (!plan.aggregate || plan.metric.joins().isEmpty()) return;
        var reachable = new HashSet<>(plan.tables.keySet());
        for (var edge : plan.catalog.relationships()) {
            if (plan.metric.joins().contains(edge.id())) reachable.add(edge.toTable());
        }
        if (reachable.size() == plan.tables.size()) return;
        var candidates =
                plan.catalog.tables().stream()
                        .filter(t -> reachable.contains(t.name()))
                        .filter(
                                t ->
                                        plan.role.grants().stream()
                                                .anyMatch(g -> g.table().equals(t.name())))
                        .toList();
        verifyCategories(text, plan, candidates);
    }

    // Keep offsets for negation checks, but a calendar phrase cannot justify a category filter.
    static String categoryText(String question) {
        return RELATIVE_MONTH.matcher(question).replaceAll(m -> " ".repeat(m.group().length()));
    }

    private static void verifyCategories(String text, QueryPlan plan, Collection<Table> tables) {
        var fields = new HashMap<String, String>();
        for (var table : tables)
            for (var column : table.columns()) {
                if (column.sensitive()) continue;
                for (String value : column.values()) {
                    // The same label on multiple fields is not unambiguous evidence.
                    fields.merge(
                            value.toLowerCase(Locale.ROOT),
                            table.name() + "." + column.name(),
                            (a, b) -> "");
                }
            }
        for (var item : fields.entrySet()) {
            String code = item.getKey();
            if (item.getValue().isEmpty()
                    || code.isBlank()
                    || code.chars().noneMatch(Character::isLetter)) continue;
            var literal = Pattern.quote(code).replace("_", "\\E[_ ]\\Q");
            var occurrence =
                    Pattern.compile("(?<![\\p{L}\\p{N}_])" + literal + "(?![\\p{L}\\p{N}_])")
                            .matcher(text);
            if (!occurrence.find()) continue;
            var before = text.substring(0, occurrence.start());
            boolean negative =
                    before.matches("(?s).*\\b(?:not|no|without|except|exclude|excluding)\\s+$");
            boolean accounted =
                    plan.conditions.stream()
                            .anyMatch(
                                    c ->
                                            c.column().equals(item.getValue())
                                                    && c.values().size() == 1
                                                    && c.values().get(0).equalsIgnoreCase(code)
                                                    && (negative
                                                            ? "NE".equals(c.op())
                                                            : "EQ".equals(c.op())
                                                                    || "IN".equals(c.op())));
            if (!accounted)
                throw Decision.clarify("Which category should the report include or exclude?");
        }
    }
}
