package com.example.texttosql.entity;

import com.fasterxml.jackson.annotation.JsonAlias;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A domain snapshot. Required arrays retain null until semantic validation. */
public record DomainCatalog(
        Domain domain,
        int version,
        String sourceRef,
        String dialect,
        String schema,
        List<Table> tables,
        List<Relationship> relationships,
        List<BusinessDefinition> businessDefinitions,
        Security security) {

    public DomainCatalog {
        tables = copy(tables);
        relationships = copy(relationships);
        businessDefinitions = copy(businessDefinitions);
    }

    public record Domain(String id, String name) {}

    public record Table(
            String name,
            String description,
            List<String> synonyms,
            List<String> primaryKey,
            List<Column> columns) {
        public Table {
            synonyms = optionalList(synonyms);
            primaryKey = copy(primaryKey);
            columns = copy(columns);
        }
    }

    public record Column(
            String name,
            String type,
            Boolean nullable,
            String description,
            Boolean sensitive,
            List<String> values) {
        public Column {
            values = optionalList(values);
        }
    }

    public record Relationship(
            String id,
            String fromTable,
            List<String> fromColumns,
            String toTable,
            List<String> toColumns,
            String type,
            Boolean optional) {
        public Relationship {
            fromColumns = copy(fromColumns);
            toColumns = copy(toColumns);
        }
    }

    public record BusinessDefinition(
            String id,
            String category,
            String term,
            List<String> synonyms,
            List<String> roles,
            String definition,
            String table,
            List<String> grain,
            String aggregation,
            String valueColumn,
            String dateColumn,
            List<Filter> filters,
            List<String> joins,
            Map<String, String> numerators,
            String denominator,
            @JsonAlias("paymentTable") String eventTable,
            @JsonAlias("paymentDateColumn") String eventDateColumn,
            @JsonAlias("paymentStatus") String eventStatus,
            String periodUnit,
            String dateComparison,
            String compareToZero,
            List<String> requires,
            List<String> choices,
            String clarification) {
        public BusinessDefinition {
            // Earlier snapshots used these defaults. New catalogs can override them explicitly.
            if ("DERIVED".equals(category) && periodUnit == null) periodUnit = "MONTH";
            if ("TEMPORAL".equals(category) && dateComparison == null) dateComparison = "LTE";
            if ("CLASSIFICATION".equals(category)) {
                if (dateComparison == null) dateComparison = "LT";
                if (compareToZero == null) compareToZero = "GT";
            }
            synonyms = optionalList(synonyms);
            roles = copy(roles);
            grain = optionalList(grain);
            filters = optionalList(filters);
            joins = optionalList(joins);
            numerators =
                    numerators == null
                            ? Map.of()
                            : Collections.unmodifiableMap(new LinkedHashMap<>(numerators));
            requires = optionalList(requires);
            choices = optionalList(choices);
        }
    }

    public record Filter(String column, String op, Object value) {
        public Filter {
            if (value instanceof List<?> items) {
                value = copy(items);
            }
        }
    }

    public record Security(
            String tenantColumn, String tenantClaim, int maximumRows, List<Role> roles) {
        public Security {
            roles = copy(roles);
        }
    }

    public record Role(
            String role,
            String mode,
            String scopeClaim,
            List<Grant> grants,
            List<String> allowedGroupings) {
        public Role {
            grants = copy(grants);
            allowedGroupings = optionalList(allowedGroupings);
        }
    }

    public record Grant(String table, String scopeColumn, List<String> via) {
        public Grant {
            via = copy(via);
        }
    }

    private static <T> List<T> optionalList(List<T> values) {
        return values == null ? List.of() : copy(values);
    }

    private static <T> List<T> copy(List<T> values) {
        return values == null ? null : Collections.unmodifiableList(new ArrayList<>(values));
    }
}
