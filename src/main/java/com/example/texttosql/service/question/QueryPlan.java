package com.example.texttosql.service.question;

import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.entity.DomainCatalog.*;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Validates the model's intent against the signed-in role. Contains no SQL or domain vocabulary.
 */
final class QueryPlan {
    record Condition(String column, String op, List<String> values) {
        public Condition {
            values = values.stream().sorted().toList();
        }

        @Override
        public String toString() {
            return column
                    + " "
                    + op.replace('_', ' ')
                    + (values.isEmpty() ? "" : " " + String.join(", ", values));
        }
    }

    final DomainCatalog catalog;
    final QueryIntent intent;
    final Role role;
    final Map<String, Table> tables = new LinkedHashMap<>();
    final Map<String, Relationship> joins = new LinkedHashMap<>();
    final Map<String, BusinessDefinition> rules = new LinkedHashMap<>();
    final List<Condition> conditions = new ArrayList<>();
    final BusinessDefinition metric;
    BusinessDefinition source;
    String ratioAnchor;
    final boolean aggregate;
    final boolean derived;
    final boolean temporal;

    private QueryPlan(DomainCatalog catalog, UserScope scope, QueryIntent intent) {
        this.catalog = catalog;
        this.intent = intent;
        if (!catalog.domain().id().equals(scope.domainId())) throw Decision.forbidden();
        role =
                catalog.security().roles().stream()
                        .filter(r -> r.role().equals(scope.role()))
                        .findFirst()
                        .orElseThrow(Decision::forbidden);
        require(
                "RESOLVED".equals(intent.status())
                        && intent.clarification() == null
                        && intent.table() != null
                        && intent.operation() != null);
        aggregate = Set.of("COUNT", "SUM").contains(intent.operation());
        boolean detail = "DETAIL".equals(intent.operation());
        boolean calculation = "CALCULATE".equals(intent.operation());
        require(detail || aggregate || calculation);
        if (detail && !allowsDetail()) throw Decision.forbidden();
        addTable(intent.table());
        metric = intent.metric() == null ? null : rule(intent.metric());
        require(detail ? metric == null : metric != null && intent.table().equals(metric.table()));
        derived = calculation && "DERIVED".equals(metric.category());
        temporal = calculation && Set.of("CLASSIFICATION", "TEMPORAL").contains(metric.category());
        if (temporal && !allowsDetail()) throw Decision.forbidden();
        require(!calculation || derived || temporal);
        require(derived == (intent.component() != null) && temporal == (intent.asOf() != null));
        require(
                intent.limit() == null
                        || (intent.limit() > 0
                                && intent.limit() <= catalog.security().maximumRows()));
        require(intent.sort() == null || Set.of("ASC", "DESC").contains(intent.sort()));
        require(
                intent.fields().size() <= 32
                        && intent.joins().size() <= 12
                        && intent.groupBy().size() <= 8
                        && intent.filters().size() <= 24);
        require(
                aggregate == intent.fields().isEmpty()
                        && (aggregate || intent.groupBy().isEmpty()));
        require(
                new HashSet<>(intent.fields()).size() == intent.fields().size()
                        && new HashSet<>(intent.groupBy()).size() == intent.groupBy().size());
        validatePath();
        intent.fields().forEach(this::visible);
        for (String field : intent.groupBy()) {
            visible(field);
            if (!allowsDetail() && !role.allowedGroupings().contains(field))
                throw Decision.forbidden();
        }
        if (aggregate) {
            require(metric.joins().containsAll(intent.joins()));
            if (intent.limit() != null && !intent.groupBy().isEmpty()) require(intent.sort() != null);
            require(
                    "AGGREGATION".equals(metric.category())
                            && (intent.operation().equals(metric.aggregation())
                                    || "COUNT_OR_SUM".equals(metric.aggregation())));
            require(metric.requires().isEmpty());
            source = metric;
            if (intent.operation().equals("SUM"))
                visible(metric.table() + "." + metric.valueColumn());
        }
        if (derived) validateDerived();
        if (temporal) validateTemporal();
        for (var definition : rules.values()) {
            for (var filter : definition.filters()) {
                String name = definition.table() + "." + filter.column();
                visible(name);
                Object value = filter.value();
                var values =
                        value instanceof List<?> list
                                ? list.stream().map(String::valueOf).toList()
                                : value == null ? List.<String>of() : List.of(value.toString());
                conditions.add(new Condition(name, filter.op(), values));
            }
        }
        validateDates();
        for (var filter : intent.filters()) {
            var column = visible(filter.column());
            // A user may narrow the base rows, but an as-of balance needs every eligible event.
            // Only the temporal definition supplies the event status and cutoff.
            if (temporal) require(!filter.column().startsWith(source.eventTable() + "."));
            require(filter.op() != null);
            boolean nullTest = Set.of("IS_NULL", "IS_NOT_NULL").contains(filter.op());
            if (!allowsDetail() && column.values().isEmpty() && !"DATE".equals(column.type()))
                throw Decision.forbidden();
            if (nullTest) require(filter.value() == null);
            else {
                require(filter.value() != null && filter.value().length() <= 128);
                if (column.type().equals("DATE")) {
                    require(Set.of("EQ", "NE", "LT", "LTE", "GT", "GTE").contains(filter.op()));
                    require(LocalDate.parse(filter.value()).toString().equals(filter.value()));
                } else
                    require(
                            Set.of("EQ", "NE").contains(filter.op())
                                    && column.values().contains(filter.value()));
            }
            condition(filter.column(), filter.op(), filter.value());
        }
    }

    static QueryPlan validate(DomainCatalog catalog, UserScope scope, QueryIntent intent) {
        try {
            return new QueryPlan(catalog, scope, intent);
        } catch (Decision e) {
            throw e;
        } catch (RuntimeException malformed) {
            throw Decision.invalidPlan();
        }
    }

    private void validatePath() {
        for (String id : intent.joins()) {
            var edge =
                    catalog.relationships().stream()
                            .filter(r -> r.id().equals(id))
                            .findFirst()
                            .orElseThrow(Decision::invalidPlan);
            require(joins.putIfAbsent(id, edge) == null);
            addTable(edge.fromTable());
            addTable(edge.toTable());
        }
        // Only a connected tree is allowed. Following parent keys prevents aggregate fan-out.
        var seen = new HashSet<>(Set.of(intent.table()));
        for (int i = 0; i < joins.size(); i++)
            for (var edge : joins.values()) {
                if (seen.contains(edge.fromTable())) seen.add(edge.toTable());
                if (!aggregate && seen.contains(edge.toTable())) seen.add(edge.fromTable());
            }
        require(seen.equals(tables.keySet()) && tables.size() == joins.size() + 1);
    }

    private void validateDates() {
        require((intent.from() == null) == (intent.until() == null));
        if (intent.from() == null) {
            require(intent.dateColumn() == null);
            return;
        }
        require(!temporal && intent.from().isBefore(intent.until()));
        String field =
                source == null ? intent.dateColumn() : source.table() + "." + source.dateColumn();
        require(
                field != null
                        && (intent.dateColumn() == null || field.equals(intent.dateColumn())));
        require("DATE".equals(visible(field).type()));
        condition(field, "GTE", intent.from().toString());
        condition(field, "LT", intent.until().toString());
    }

    private void validateDerived() {
        String id = metric.numerators().get(intent.component());
        require(id != null && intent.from() != null && metric.joins().containsAll(intent.joins()));
        source = rule(id);
        require(tables.containsKey(source.table()) && "AGGREGATION".equals(source.category()));
        require(source.requires().isEmpty());
        require(intent.fields().equals(List.of(metric.table() + "." + metric.denominator())));
        String component = categoryField(metric.table(), intent.component());
        ratioAnchor = validateRatioPath(component);
        LocalDate start = intent.from();
        LocalDate end = intent.until();
        require(
                switch (metric.periodUnit()) {
                    case "DAY" -> start.plusDays(1).equals(end);
                    case "MONTH" -> start.getDayOfMonth() == 1 && start.plusMonths(1).equals(end);
                    case "QUARTER" ->
                            start.getDayOfMonth() == 1
                                    && (start.getMonthValue() - 1) % 3 == 0
                                    && start.plusMonths(3).equals(end);
                    case "YEAR" -> start.getDayOfYear() == 1 && start.plusYears(1).equals(end);
                    default -> false;
                });
        condition(metric.table() + "." + metric.dateColumn(), "EQ", intent.from().toString());
        condition(component, "EQ", intent.component());
    }

    // A single shared parent must survive even when the period has no facts or no goal.
    // Follow many-to-one keys from the numerator. A second child collection would multiply it.
    private String validateRatioPath(String component) {
        var parents = new HashMap<String, Relationship>();
        for (var edge : joins.values())
            require(parents.putIfAbsent(edge.fromTable(), edge) == null);
        var goal = parents.remove(metric.table());
        require(goal != null);
        var fixed = new HashSet<>(goal.fromColumns());
        fixed.add(metric.dateColumn());
        fixed.add(component.substring(component.indexOf('.') + 1));
        require(fixed.containsAll(metric.grain()));
        String current = source.table();
        while (!current.equals(goal.toTable())) {
            var edge = parents.remove(current);
            require(edge != null);
            current = edge.toTable();
        }
        require(parents.isEmpty());
        return goal.toTable();
    }

    private void validateTemporal() {
        boolean classification = metric.category().equals("CLASSIFICATION");
        if (classification) require(metric.requires().size() == 1);
        source = classification ? rule(metric.requires().get(0)) : metric;
        require(source.category().equals("TEMPORAL") && source.table().equals(metric.table()));
        require(
                source.joins().containsAll(intent.joins())
                        && tables.containsKey(source.eventTable()));
        // Grouping by an allocation would split one balance into multiple partial balances.
        require(intent.fields().stream().noneMatch(f -> f.startsWith(source.eventTable() + ".")));
        // Only the event rows may repeat per base row. Additional dimensions must be parents.
        var seen = new HashSet<>(Set.of(source.table()));
        for (int i = 0; i < joins.size(); i++)
            for (var edge : joins.values()) {
                if (edge.fromTable().equals(source.eventTable()))
                    require(edge.toTable().equals(source.table()));
                else if (seen.contains(edge.fromTable())) seen.add(edge.toTable());
            }
        require(!seen.contains(source.eventTable()) && seen.size() + 1 == tables.size());
        condition(
                categoryField(source.eventTable(), source.eventStatus()),
                "EQ",
                source.eventStatus());
        condition(
                source.eventTable() + "." + source.eventDateColumn(),
                source.dateComparison(),
                intent.asOf().toString());
        if (classification)
            condition(
                    source.table() + "." + source.dateColumn(),
                    metric.dateComparison(),
                    intent.asOf().toString());
    }

    private String categoryField(String table, String value) {
        var found =
                tables.get(table).columns().stream()
                        .filter(c -> !c.sensitive() && c.values().contains(value))
                        .toList();
        require(found.size() == 1);
        return table + "." + found.get(0).name();
    }

    private void condition(String field, String op, String value) {
        visible(field);
        conditions.add(new Condition(field, op, value == null ? List.of() : List.of(value)));
    }

    private BusinessDefinition rule(String id) {
        var rule =
                catalog.businessDefinitions().stream()
                        .filter(d -> d.id().equals(id))
                        .findFirst()
                        .orElseThrow(Decision::invalidPlan);
        if (!rule.roles().contains(role.role())) throw Decision.forbidden();
        rules.put(id, rule);
        return rule;
    }

    private void addTable(String name) {
        if (role.grants().stream().noneMatch(g -> g.table().equals(name)))
            throw Decision.forbidden();
        tables.put(
                name,
                catalog.tables().stream()
                        .filter(t -> t.name().equals(name))
                        .findFirst()
                        .orElseThrow(Decision::invalidPlan));
    }

    private boolean allowsDetail() {
        return "DETAIL_AND_AGGREGATE".equals(role.mode());
    }

    Column visible(String field) {
        int dot = field.indexOf('.');
        require(dot > 0 && tables.containsKey(field.substring(0, dot)));
        var column =
                tables.get(field.substring(0, dot)).columns().stream()
                        .filter(c -> c.name().equals(field.substring(dot + 1)))
                        .findFirst()
                        .orElseThrow(Decision::invalidPlan);
        if (!Boolean.FALSE.equals(column.sensitive())) throw Decision.forbidden();
        return column;
    }

    List<QueryIntent.Filter> dateFilters() {
        return intent.filters().stream()
                .filter(f -> f.value() != null && "DATE".equals(visible(f.column()).type()))
                .toList();
    }

    boolean hasPeriod() {
        return intent.from() != null || intent.asOf() != null || !dateFilters().isEmpty();
    }

    String period() {
        if (intent.asOf() != null) return "As of " + intent.asOf();
        if (intent.from() != null)
            return intent.from() + " inclusive to " + intent.until() + " exclusive";
        var dates = dateFilters();
        if (dates.isEmpty()) return "All available dates";
        return dates.stream()
                .map(f -> f.column() + " " + f.op() + " " + f.value())
                .collect(Collectors.joining(", "));
    }

    String label() {
        return metric == null ? intent.table() : metric.term();
    }

    String meaning() {
        return rules.values().stream()
                .map(BusinessDefinition::definition)
                .collect(Collectors.joining(" "));
    }

    private static void require(boolean valid) {
        if (!valid) throw Decision.invalidPlan();
    }
}
