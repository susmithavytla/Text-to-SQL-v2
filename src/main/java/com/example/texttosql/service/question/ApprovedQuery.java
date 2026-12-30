package com.example.texttosql.service.question;

import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.Decision;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Internal boundary between validation and the restricted database executor. */
record ApprovedQuery(String sql, Map<String, Object> parameters, List<String> relations) {
    ApprovedQuery(String sql, Map<String, Object> parameters) {
        this(sql, parameters, List.of());
    }

    ApprovedQuery {
        parameters = Map.copyOf(parameters);
        relations = List.copyOf(relations);
    }

    /** Row policies may depend on parent or membership tables absent from the SQL itself. */
    static List<String> scopedRelations(
            DomainCatalog catalog, DomainCatalog.Role role, Set<String> selected) {
        var tables = new LinkedHashSet<>(selected);
        var paths =
                role.grants().stream()
                        .filter(g -> selected.contains(g.table()))
                        .flatMap(g -> g.via().stream())
                        .collect(Collectors.toSet());
        for (var edge : catalog.relationships()) {
            if (paths.remove(edge.id())) {
                tables.add(edge.fromTable());
                tables.add(edge.toTable());
            }
        }
        if (!paths.isEmpty()) throw Decision.forbidden();
        return tables.stream().map(t -> catalog.schema() + "." + t).toList();
    }
}
