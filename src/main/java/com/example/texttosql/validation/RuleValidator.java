package com.example.texttosql.validation;

import static com.example.texttosql.validation.CatalogValidator.*;

import com.example.texttosql.entity.DomainCatalog.BusinessDefinition;
import com.example.texttosql.entity.DomainCatalog.Column;
import com.example.texttosql.entity.DomainCatalog.Filter;
import com.example.texttosql.entity.DomainCatalog.Relationship;
import com.example.texttosql.entity.DomainCatalog.Table;
import com.example.texttosql.exception.CatalogException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One per validation. Rules may refer forward to later definitions in the package. */
record RuleValidator(
        Map<String, Table> tables,
        Map<String, Map<String, Column>> columns,
        Map<String, Relationship> edges,
        Map<String, Set<String>> grants) {

    private static final Logger log = LoggerFactory.getLogger(RuleValidator.class);

    void validate(List<BusinessDefinition> rules) {
        log.debug("Checking business definitions and dependencies");
        var byId = index(rules, BusinessDefinition::id, "businessDefinitions");
        Set<String> aliases = new HashSet<>();
        for (int i = 0; i < rules.size(); i++) {
            BusinessDefinition rule = rules.get(i);
            String path = "businessDefinitions[" + i + "]";
            text(rule.definition(), path + ".definition");
            checkAliases(aliases, rule.term(), rule.synonyms(), path);
            unique(rule.roles(), path + ".roles");
            for (String role : rule.roles()) {
                reference(grants, role, path + ".roles");
            }
            inspectRule(rule, path, byId);
        }
        checkDependencies(byId);
        log.debug("Validated {} definitions and their dependencies", byId.size());
    }

    private void inspectRule(
            BusinessDefinition rule, String path, Map<String, BusinessDefinition> byId) {
        String category = text(rule.category(), path + ".category");
        require(
                rule.periodUnit() == null
                        || category.equals("DERIVED")
                                && Set.of("DAY", "MONTH", "QUARTER", "YEAR")
                                        .contains(rule.periodUnit()),
                path + ".periodUnit",
                "Expected a supported calendar period on a derived metric");
        var comparisons = Set.of("EQ", "NE", "LT", "LTE", "GT", "GTE");
        require(
                rule.dateComparison() == null
                        || Set.of("CLASSIFICATION", "TEMPORAL").contains(category)
                                && comparisons.contains(rule.dateComparison()),
                path + ".dateComparison",
                "Invalid date comparison");
        require(
                rule.compareToZero() == null
                        || category.equals("CLASSIFICATION")
                                && comparisons.contains(rule.compareToZero()),
                path + ".compareToZero",
                "Invalid result comparison");
        if (category.equals("AMBIGUITY")) {
            unique(rule.choices(), path + ".choices");
            require(
                    rule.choices().size() >= 2,
                    path + ".choices",
                    "At least two choices are required");
            text(rule.clarification(), path + ".clarification");
            require(
                    rule.table() == null
                            && rule.grain().isEmpty()
                            && rule.joins().isEmpty()
                            && rule.filters().isEmpty()
                            && rule.dateColumn() == null,
                    path,
                    "Ambiguity requires choices only");
        } else {
            require(
                    rule.choices().isEmpty() && rule.clarification() == null,
                    path,
                    "Unexpected clarification fields");
            Table base = reference(tables, rule.table(), path + ".table");
            Set<String> reachable = connectedTables(rule, path);
            for (String dependency : rule.requires()) {
                var target = reference(byId, dependency, path + ".requires");
                require(
                        reachable.contains(target.table()),
                        path + ".requires",
                        "Dependency has no declared join path");
            }
            for (String role : rule.roles()) {
                require(
                        grants.get(role).containsAll(reachable),
                        path + ".roles",
                        "Role lacks required table grants");
            }
            if (!category.equals("CLASSIFICATION") || !rule.grain().isEmpty()) {
                require(
                        rule.grain().equals(base.primaryKey()),
                        path + ".grain",
                        "Expected the base table key");
            }
            Map<String, Column> fields = columns.get(base.name());
            if (!category.equals("CLASSIFICATION") || rule.dateColumn() != null) {
                checkDate(fields, rule.dateColumn(), path + ".dateColumn");
            }
            for (int i = 0; i < rule.filters().size(); i++) {
                checkFilter(rule.filters().get(i), fields, path + ".filters[" + i + "]");
            }
            switch (category) {
                case "AGGREGATION" -> {
                    String op = text(rule.aggregation(), path + ".aggregation");
                    require(
                            Set.of("COUNT", "SUM", "COUNT_OR_SUM").contains(op),
                            path + ".aggregation",
                            "Unsupported aggregation");
                    if (!op.equals("COUNT") || rule.valueColumn() != null) {
                        checkMeasure(fields, rule.valueColumn(), path + ".valueColumn");
                    }
                }
                case "TEMPORAL" -> {
                    require(
                            rule.eventTable() != null
                                    && !base.name().equals(rule.eventTable())
                                    && reachable.contains(rule.eventTable()),
                            path + ".eventTable",
                            "Event table must be joined to the base table");
                    var events = columns.get(rule.eventTable());
                    checkDate(events, rule.eventDateColumn(), path + ".eventDateColumn");
                    String status = text(rule.eventStatus(), path + ".eventStatus");
                    require(
                            events.values().stream().anyMatch(c -> c.values().contains(status)),
                            path + ".eventStatus",
                            "Unknown event status");
                }
                case "CLASSIFICATION" -> nonempty(rule.requires(), path + ".requires");
                case "DERIVED" -> {
                    checkMeasure(fields, rule.denominator(), path + ".denominator");
                    require(
                            !rule.numerators().isEmpty(),
                            path + ".numerators",
                            "A numerator is required");
                    for (String key : rule.numerators().keySet()) {
                        text(key, path + ".numerators");
                        var source =
                                reference(byId, rule.numerators().get(key), path + ".numerators");
                        require(
                                "AGGREGATION".equals(source.category())
                                        && reachable.contains(source.table()),
                                path + ".numerators",
                                "Expected a reachable aggregate definition");
                        require(
                                fields.values().stream().anyMatch(c -> c.values().contains(key)),
                                path + ".numerators",
                                "Unknown metric code");
                    }
                }
                default ->
                        throw CatalogException.invalid(
                                path + ".category", "Unknown business rule category");
            }
        }
        require(
                category.equals("DERIVED")
                        || (rule.numerators().isEmpty() && rule.denominator() == null),
                path,
                "Unexpected derived metric fields");
        require(
                category.equals("TEMPORAL")
                        || (rule.eventTable() == null
                                && rule.eventDateColumn() == null
                                && rule.eventStatus() == null),
                path,
                "Unexpected temporal fields");
        require(
                category.equals("AGGREGATION")
                        || (rule.aggregation() == null && rule.valueColumn() == null),
                path,
                "Unexpected aggregation fields");
    }

    private Set<String> connectedTables(BusinessDefinition rule, String path) {
        Set<String> reachable = new HashSet<>();
        reachable.add(rule.table());
        if (rule.joins().isEmpty()) {
            return reachable;
        }
        unique(rule.joins(), path + ".joins");
        Map<String, Set<String>> neighbors = new HashMap<>();
        for (String id : rule.joins()) {
            Relationship edge = reference(edges, id, path + ".joins");
            neighbors.computeIfAbsent(edge.fromTable(), key -> new HashSet<>()).add(edge.toTable());
            neighbors.computeIfAbsent(edge.toTable(), key -> new HashSet<>()).add(edge.fromTable());
        }
        var queue = new ArrayDeque<>(reachable);
        while (!queue.isEmpty()) {
            for (String next : neighbors.getOrDefault(queue.remove(), Set.of())) {
                if (reachable.add(next)) {
                    queue.add(next);
                }
            }
        }
        require(
                reachable.containsAll(neighbors.keySet()),
                path + ".joins",
                "Disconnected join graph");
        return reachable;
    }

    private static void checkDependencies(Map<String, BusinessDefinition> rules) {
        Map<String, Integer> remaining = new HashMap<>();
        Map<String, Set<String>> dependents = new HashMap<>();
        var ready = new ArrayDeque<String>();
        for (BusinessDefinition rule : rules.values()) {
            String path = "businessDefinitions." + rule.id();
            if (!rule.requires().isEmpty()) {
                unique(rule.requires(), path + ".requires");
            }
            Set<String> dependencies = new HashSet<>(rule.requires());
            dependencies.addAll(rule.numerators().values());
            dependencies.addAll(rule.choices());
            for (String dependency : dependencies) {
                BusinessDefinition referenced = reference(rules, dependency, path);
                require(
                        referenced.roles().containsAll(rule.roles()),
                        path,
                        "Dependent rule unavailable to a role");
                dependents.computeIfAbsent(dependency, key -> new HashSet<>()).add(rule.id());
            }
            remaining.put(rule.id(), dependencies.size());
            if (dependencies.isEmpty()) {
                ready.add(rule.id());
            }
        }
        int visited = 0;
        while (!ready.isEmpty()) {
            visited++;
            for (String id : dependents.getOrDefault(ready.remove(), Set.of())) {
                if (remaining.merge(id, -1, Integer::sum) == 0) {
                    ready.add(id);
                }
            }
        }
        require(visited == rules.size(), "businessDefinitions", "Cyclic definition dependency");
    }

    private static void checkDate(Map<String, Column> fields, String name, String path) {
        require(
                reference(fields, name, path).type().equals("DATE"),
                path,
                "Expected a date column");
    }

    private static void checkMeasure(Map<String, Column> fields, String name, String path) {
        Column column = reference(fields, name, path);
        String type = column.type();
        require(
                !column.sensitive()
                        && (type.startsWith("NUMERIC(")
                                || type.equals("BIGINT")
                                || type.equals("INTEGER")),
                path,
                "Expected a non-sensitive numeric measure");
    }

    private static void checkFilter(Filter filter, Map<String, Column> fields, String path) {
        required(filter, path);
        Column column = reference(fields, filter.column(), path + ".column");
        switch (text(filter.op(), path + ".op")) {
            case "IS_NULL", "IS_NOT_NULL" ->
                    require(filter.value() == null, path, "Null checks take no value");
            case "EQ", "NE" -> checkValue(column, filter.value(), path);
            case "IN" -> {
                if (!(filter.value() instanceof List<?> values) || values.isEmpty()) {
                    throw CatalogException.invalid(path, "IN requires a non-empty array");
                }
                for (Object item : values) {
                    checkValue(column, item, path);
                }
            }
            default -> throw CatalogException.invalid(path + ".op", "Unsupported filter operator");
        }
    }

    private static void checkValue(Column column, Object value, String path) {
        boolean valid;
        try {
            valid =
                    switch (column.type()) {
                        case "BOOLEAN" -> value instanceof Boolean;
                        case "DATE" ->
                                value instanceof String date
                                        && LocalDate.parse(date).toString().equals(date);
                        case "BIGINT", "INTEGER" ->
                                value instanceof Number n && fitsInteger(column.type(), n);
                        default ->
                                column.type().startsWith("NUMERIC(")
                                        ? value instanceof Number n && fitsDecimal(column.type(), n)
                                        : value instanceof String s && fitsText(column.type(), s);
                    };
        } catch (DateTimeParseException
                | ArithmeticException
                | NumberFormatException invalidValue) {
            valid = false;
        }
        require(
                valid && (column.values().isEmpty() || column.values().contains(value)),
                path + ".value",
                "Filter value falls outside the declared type or allowed values");
    }

    private static boolean fitsInteger(String type, Number number) {
        var value = new BigDecimal(number.toString());
        if (type.equals("BIGINT")) {
            value.longValueExact();
        } else {
            value.intValueExact();
        }
        return true;
    }

    private static boolean fitsDecimal(String type, Number number) {
        var match = NUMERIC.matcher(type);
        if (!match.matches()) {
            return false;
        }
        int precision = Integer.parseInt(match.group(1));
        int scale = Integer.parseInt(match.group(2));
        var value = new BigDecimal(number.toString()).stripTrailingZeros();
        return value.signum() == 0
                || (value.scale() <= scale
                        && value.precision() - value.scale() <= precision - scale);
    }
}
