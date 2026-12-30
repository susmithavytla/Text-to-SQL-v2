package com.example.texttosql.service.question;

import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.entity.DomainCatalog.Grant;
import com.example.texttosql.entity.DomainCatalog.Role;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.stream.Collectors;

/** Return only observed, catalog-approved categories, without exposing individual records. */
@Component
public final class SampleValues {
    private static final int MAX_COLUMNS = 12;
    private static final int MAX_VALUES = 3;
    private static final int MAX_CATEGORIES = 32;
    private final QueryMcp queries;

    private record Field(String name, List<String> categories) {}

    SampleValues(QueryMcp queries) {
        this.queries = queries;
    }

    Map<String, List<String>> read(
            DomainCatalog catalog, Role role, UserScope scope, Set<String> selectedTables) {
        return queries.samples(catalog, role, scope, selectedTables);
    }

    static Map<String, List<String>> collect(
            SafeQueryExecutor executor, DomainCatalog catalog, Role role,
            UserScope scope, Set<String> selectedTables) {
        if (!catalog.domain().id().equals(scope.domainId())
                || !role.role().equals(scope.role())
                || !catalog.security().roles().contains(role)) throw Decision.forbidden();
        var granted = role.grants().stream().map(Grant::table).collect(Collectors.toSet());
        var fields = new ArrayList<Field>();
        var sampledTables = new LinkedHashSet<String>();
        var sql = new StringJoiner(" UNION ALL ");
        var binds = new LinkedHashMap<String, Object>();
        for (var table : catalog.tables()) {
            if (!granted.contains(table.name())
                    || selectedTables != null && !selectedTables.contains(table.name())) continue;
            for (var column : table.columns()) {
                String key = table.name() + "." + column.name();
                var categories = column.values();
                if (!Boolean.FALSE.equals(column.sensitive())
                        || categories.isEmpty()
                        || categories.size() > MAX_CATEGORIES
                        || categories.stream().anyMatch(v -> v.length() > 64)
                        || (!role.mode().equals("DETAIL_AND_AGGREGATE")
                                && !role.allowedGroupings().contains(key))) continue;
                int index = fields.size();
                if (index == MAX_COLUMNS) break;
                fields.add(new Field(key, categories));
                sampledTables.add(table.name());
                String relation = identifier(catalog.schema()) + "." + identifier(table.name());
                String name = identifier(column.name());
                // All identifiers originate in the validated catalog. Category values are binds.
                // Never expose examples from a table where PostgreSQL RLS is inactive for this
                // reader.
                sql.add(
                        ("""
                         (SELECT DISTINCT %1$d AS field_index, %2$s AS example FROM %3$s
                         WHERE pg_catalog.row_security_active(CAST(:relation%1$d AS regclass))
                           AND %2$s IN (:categories%1$d) ORDER BY example LIMIT %4$d)
                         """)
                                .formatted(index, name, relation, MAX_VALUES));
                binds.put("relation" + index, relation);
                binds.put("categories" + index, categories);
            }
        }
        if (fields.isEmpty()) return Map.of();
        int limit = Math.min(catalog.security().maximumRows(), fields.size() * MAX_VALUES);
        var relations = ApprovedQuery.scopedRelations(catalog, role, sampledTables);
        var result =
                executor.execute(new ApprovedQuery(sql.toString(), binds, relations), scope, limit);
        var examples = new LinkedHashMap<String, List<String>>();
        for (var row : result.rows()) {
            int index = ((Number) row.get(0)).intValue();
            if (index < 0 || index >= fields.size()) throw Decision.invalidPlan();
            var field = fields.get(index);
            if (!(row.get(1) instanceof String value) || !field.categories().contains(value)) {
                throw Decision.invalidPlan();
            }
            examples.computeIfAbsent(field.name(), ignored -> new ArrayList<>()).add(value);
        }
        return examples;
    }

    private static String identifier(String name) {
        if (!name.matches("[a-z][a-z0-9_]{0,62}")) throw Decision.invalidPlan();
        return "\"" + name + "\"";
    }
}
