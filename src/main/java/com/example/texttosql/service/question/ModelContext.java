package com.example.texttosql.service.question;

import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.entity.DomainCatalog.BusinessDefinition;
import com.example.texttosql.entity.DomainCatalog.Column;
import com.example.texttosql.entity.DomainCatalog.Grant;
import com.example.texttosql.entity.DomainCatalog.Relationship;
import com.example.texttosql.entity.DomainCatalog.Role;
import com.example.texttosql.entity.DomainCatalog.Table;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Builds a fresh, role-specific projection of the active catalog for each model call. */
@Component
public final class ModelContext {
    private static final Logger log = LoggerFactory.getLogger(ModelContext.class);
    private final SampleValues samples;
    private final JsonMapper json;

    public ModelContext(SampleValues samples, JsonMapper json) {
        this.samples = samples;
        this.json = json;
    }

    public Map<String, Object> build(
            DomainCatalog catalog, UserScope scope, boolean includeExamples) {
        return build(catalog, scope, includeExamples, null);
    }

    Map<String, Object> build(
            DomainCatalog catalog, UserScope scope, boolean includeExamples, QueryPlan plan) {
        if (scope == null || !catalog.domain().id().equals(scope.domainId()))
            throw Decision.forbidden();
        var role =
                catalog.security().roles().stream()
                        .filter(r -> r.role().equals(scope.role()))
                        .findFirst()
                        .orElseThrow(Decision::forbidden);
        Set<String> grants = role.grants().stream().map(Grant::table).collect(Collectors.toSet());
        if (plan != null && (plan.catalog != catalog || !role.equals(plan.role)))
            throw Decision.forbidden();
        var grantedTables =
                catalog.tables().stream().filter(t -> grants.contains(t.name())).toList();
        var grantedJoins =
                catalog.relationships().stream()
                        .filter(r -> grants.contains(r.fromTable()) && grants.contains(r.toTable()))
                        .toList();
        var visible = new LinkedHashMap<String, Column>();
        for (var table : grantedTables) {
            for (var column : table.columns()) {
                if (Boolean.FALSE.equals(column.sensitive()))
                    visible.put(table.name() + "." + column.name(), column);
            }
        }
        // First establish the complete authorized view. A draft can only narrow that view.
        var rules = definitions(catalog, role, grants, grantedJoins, visible, plan);
        var tables =
                plan == null
                        ? grantedTables
                        : grantedTables.stream()
                                .filter(t -> plan.tables.containsKey(t.name()))
                                .toList();
        var joins =
                plan == null
                        ? grantedJoins
                        : grantedJoins.stream()
                                .filter(r -> plan.joins.containsKey(r.id()))
                                .toList();
        var keys = new HashSet<String>();
        for (var table : tables) table.primaryKey().forEach(k -> keys.add(table.name() + "." + k));
        for (var join : joins) {
            join.fromColumns().forEach(k -> keys.add(join.fromTable() + "." + k));
            join.toColumns().forEach(k -> keys.add(join.toTable() + "." + k));
        }
        Map<String, List<String>> examples =
                includeExamples
                        ? samples.read(
                                catalog, role, scope, plan == null ? grants : plan.tables.keySet())
                        : Map.of();
        var context = new LinkedHashMap<String, Object>();
        context.put("domainId", catalog.domain().id());
        context.put("version", catalog.version());
        context.put("name", catalog.domain().name());
        context.put("dialect", catalog.dialect());
        context.put("schema", catalog.schema());
        context.put("role", role.role());
        context.put("mode", role.mode());
        context.put("maximumRows", catalog.security().maximumRows());
        context.put(
                "allowedGroupings",
                role.allowedGroupings().stream()
                        .filter(g -> plan == null || plan.intent.groupBy().contains(g))
                        .filter(g -> !g.contains(".") || visible.containsKey(g))
                        .toList());
        context.put(
                "tables", tables.stream().map(t -> tableView(t, keys, examples, plan)).toList());
        context.put("relationships", joins);
        context.put("businessDefinitions", rules);
        log.debug(
                "Model context tables={} relationships={} definitions={} sampledColumns={}",
                tables.size(),
                joins.size(),
                rules.size(),
                examples.size());
        return context;
    }

    private static Map<String, Object> tableView(
            Table table, Set<String> keys, Map<String, List<String>> examples, QueryPlan plan) {
        var columns = new ArrayList<Map<String, Object>>();
        for (var column : table.columns()) {
            String qualified = table.name() + "." + column.name();
            boolean restricted = !Boolean.FALSE.equals(column.sensitive());
            if (restricted && !keys.contains(qualified)) continue;
            var field = new LinkedHashMap<String, Object>();
            field.put("name", column.name());
            field.put("type", column.type());
            field.put("nullable", column.nullable());
            field.put("sensitive", restricted);
            if (restricted) {
                // Reveal only structural information needed to join or identify the row grain.
                field.put("joinOnly", true);
            } else if (plan != null
                    && plan.derived
                    && table.name().equals(plan.metric.table())
                    && column.values().contains(plan.intent.component())) {
                // The description and observed values may list other, unselected components.
                field.put("values", List.of(plan.intent.component()));
            } else {
                field.put("description", column.description());
                field.put("values", column.values());
                if (examples.containsKey(qualified)) field.put("examples", examples.get(qualified));
            }
            columns.add(field);
        }
        return Map.of(
                "name",
                table.name(),
                "description",
                table.description(),
                "synonyms",
                table.synonyms(),
                "primaryKey",
                table.primaryKey(),
                "columns",
                columns);
    }

    private List<Map<String, Object>> definitions(
            DomainCatalog catalog,
            Role role,
            Set<String> grants,
            List<Relationship> joins,
            Map<String, Column> visible,
            QueryPlan plan) {
        var joinIds = joins.stream().map(Relationship::id).collect(Collectors.toSet());
        var allowed = new LinkedHashMap<String, BusinessDefinition>();
        for (var rule : catalog.businessDefinitions()) {
            if (!rule.roles().contains(role.role())
                    || (rule.table() != null && !grants.contains(rule.table()))
                    || !joinIds.containsAll(rule.joins())
                    || !visibleReferences(rule, visible)) continue;
            allowed.put(rule.id(), rule);
        }
        // Close over dependencies so a hidden rule cannot leak via a derived metric or choice.
        boolean changed;
        do {
            changed =
                    allowed.values()
                            .removeIf(
                                    r ->
                                            !allowed.keySet().containsAll(r.requires())
                                                    || !allowed.keySet().containsAll(r.choices())
                                                    || !allowed.keySet()
                                                            .containsAll(r.numerators().values()));
        } while (changed);
        if (plan != null) {
            if (!allowed.keySet().containsAll(plan.rules.keySet())) throw Decision.invalidPlan();
            allowed.keySet().retainAll(plan.rules.keySet());
        }
        return allowed.values().stream()
                .map(
                        rule -> {
                            Map<String, Object> view =
                                    json.convertValue(
                                            rule,
                                            new TypeReference<LinkedHashMap<String, Object>>() {});
                            view.values().removeIf(Objects::isNull);
                            view.put("roles", List.of(role.role()));
                            if (plan != null) narrowDefinition(view, rule, plan);
                            return view;
                        })
                .toList();
    }

    private static void narrowDefinition(
            Map<String, Object> view, BusinessDefinition rule, QueryPlan plan) {
        // The catalog can describe several valid paths. Emit only the path the plan validated.
        if (!plan.tables.containsKey(rule.table())
                || (rule.eventTable() != null && !plan.tables.containsKey(rule.eventTable()))
                || !plan.rules.keySet().containsAll(rule.requires())
                || !rule.choices().isEmpty()) throw Decision.invalidPlan();
        view.put("joins", rule.joins().stream().filter(plan.joins::containsKey).toList());
        if (!rule.numerators().isEmpty()) {
            String component = plan.intent.component();
            String numerator = rule.numerators().get(component);
            if (!plan.rules.containsKey(numerator)) throw Decision.invalidPlan();
            view.put("numerators", Map.of(component, numerator));
        }
    }

    private static boolean visibleReferences(BusinessDefinition rule, Map<String, Column> visible) {
        var fields =
                Stream.concat(
                        Stream.of(rule.valueColumn(), rule.dateColumn(), rule.denominator()),
                        rule.filters().stream().map(DomainCatalog.Filter::column));
        if (fields.filter(Objects::nonNull)
                .anyMatch(c -> !visible.containsKey(rule.table() + "." + c))) return false;
        if (rule.eventTable() != null) {
            return visible.containsKey(rule.eventTable() + "." + rule.eventDateColumn())
                    && declared(visible, rule.eventTable(), rule.eventStatus());
        }
        return rule.numerators().keySet().stream()
                .allMatch(k -> declared(visible, rule.table(), k));
    }

    private static boolean declared(Map<String, Column> visible, String table, String value) {
        return visible.entrySet().stream()
                .anyMatch(
                        e ->
                                e.getKey().startsWith(table + ".")
                                        && e.getValue().values().contains(value));
    }
}
