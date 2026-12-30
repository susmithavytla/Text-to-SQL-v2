package com.example.texttosql.validation;

import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.entity.DomainCatalog.Column;
import com.example.texttosql.entity.DomainCatalog.Grant;
import com.example.texttosql.entity.DomainCatalog.Relationship;
import com.example.texttosql.entity.DomainCatalog.Role;
import com.example.texttosql.entity.DomainCatalog.Security;
import com.example.texttosql.entity.DomainCatalog.Table;
import com.example.texttosql.exception.CatalogException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Verifies the internal consistency of a catalog before inspecting any live schema. */
@Component
public final class CatalogValidator {
    private static final Logger log = LoggerFactory.getLogger(CatalogValidator.class);
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{0,62}");
    private static final Pattern CLAIM = Pattern.compile("[a-z][a-zA-Z0-9_]{0,62}");
    static final Pattern NUMERIC = Pattern.compile("NUMERIC\\(([1-9][0-9]{0,3}),(0|[1-9][0-9]{0,3})\\)");

    public void validate(DomainCatalog catalog) {
        required(catalog, "catalog");
        var domain = required(catalog.domain(), "domain");
        require(text(domain.id(), "domain.id").matches("[a-z][a-z0-9_-]{0,62}"), "domain.id", "Invalid domain ID");
        text(domain.name(), "domain.name");
        require(catalog.version() > 0, "version", "Expected a positive version");
        identifier(catalog.sourceRef(), "sourceRef");
        identifier(catalog.schema(), "schema");
        require("POSTGRESQL".equals(catalog.dialect()), "dialect", "Unsupported dialect");

        Security policy = required(catalog.security(), "security");
        identifier(policy.tenantColumn(), "security.tenantColumn");
        claim(policy.tenantClaim(), "security.tenantClaim");
        require(policy.maximumRows() >= 1 && policy.maximumRows() <= 200, "security.maximumRows", "Expected 1 to 200 rows");

        var tables = index(catalog.tables(), Table::name, "tables");
        var columns = inspectTables(catalog.tables(), policy.tenantColumn());
        var edges = indexEntries(required(catalog.relationships(), "relationships"), Relationship::id, "relationships");
        inspectEdges(catalog.relationships(), tables, columns, policy.tenantColumn());
        var grants = inspectRoles(policy, columns, edges);
        new RuleValidator(tables, columns, edges, grants).validate(catalog.businessDefinitions());
        log.debug("Validated metadata for {} tables, {} relationships and {} rules",
                tables.size(), edges.size(), catalog.businessDefinitions().size());
    }

    private static Map<String, Map<String, Column>> inspectTables(List<Table> tables, String tenant) {
        Map<String, Map<String, Column>> result = new HashMap<>();
        Set<String> aliases = new HashSet<>();
        for (int i = 0; i < tables.size(); i++) {
            String path = "tables[" + i + "]";
            Table table = tables.get(i);
            text(table.description(), path + ".description");
            checkAliases(aliases, table.name(), table.synonyms(), path);
            var columns = index(table.columns(), Column::name, path + ".columns");
            for (int j = 0; j < table.columns().size(); j++) {
                inspectColumn(table.columns().get(j), path + ".columns[" + j + "]");
            }
            String key = path + ".primaryKey";
            unique(table.primaryKey(), key);
            require(table.primaryKey().contains(tenant), key, "Primary key must include the tenant column");
            for (String name : table.primaryKey()) {
                require(!reference(columns, name, key).nullable(), key, "Primary key columns must be non-nullable");
            }
            Column scope = columns.get(tenant);
            require("BIGINT".equals(scope.type()) && scope.sensitive(), key, "Expected a sensitive BIGINT tenant key");
            result.put(table.name(), columns);
        }
        return result;
    }

    private static void inspectColumn(Column column, String path) {
        text(column.description(), path + ".description");
        required(column.sensitive(), path + ".sensitive");
        required(column.nullable(), path + ".nullable");
        String type = text(column.type(), path + ".type");
        var decimal = NUMERIC.matcher(type);
        if (decimal.matches()) {
            int precision = Integer.parseInt(decimal.group(1));
            int scale = Integer.parseInt(decimal.group(2));
            require(precision <= 1000 && scale <= precision, path + ".type", "Invalid precision or scale");
        } else {
            require(Set.of("BIGINT", "INTEGER", "BOOLEAN", "DATE", "TEXT").contains(type)
                    || type.matches("VARCHAR\\([1-9][0-9]{0,5}\\)"), path + ".type", "Unsupported column type");
        }
        if (!column.values().isEmpty()) {
            require(type.equals("TEXT") || type.startsWith("VARCHAR("), path + ".values", "Expected a text column");
            unique(column.values(), path + ".values");
            for (String value : column.values()) {
                require(fitsText(type, value), path + ".values", "Value exceeds the text length");
            }
        }
    }

    static boolean fitsText(String type, String value) {
        if (type.equals("TEXT")) {
            return true;
        }
        int limit = Integer.parseInt(type.substring("VARCHAR(".length(), type.length() - 1));
        return value.codePointCount(0, value.length()) <= limit;
    }

    private static void inspectEdges(List<Relationship> edges, Map<String, Table> tables,
                                     Map<String, Map<String, Column>> columns, String tenant) {
        for (int i = 0; i < edges.size(); i++) {
            Relationship edge = edges.get(i);
            String path = "relationships[" + i + "]";
            require("MANY_TO_ONE".equals(edge.type()), path + ".type", "Expected a many-to-one relationship");
            var from = reference(columns, edge.fromTable(), path + ".fromTable");
            var to = reference(columns, edge.toTable(), path + ".toTable");
            unique(edge.fromColumns(), path + ".fromColumns");
            unique(edge.toColumns(), path + ".toColumns");
            require(edge.fromColumns().size() == edge.toColumns().size(), path, "Key lengths differ");
            int tenantPosition = edge.toColumns().indexOf(tenant);
            require(tenantPosition >= 0 && edge.fromColumns().indexOf(tenant) == tenantPosition,
                    path, "Join must equate the two tenant keys");
            // A real foreign key may include extra columns to enforce an ownership constraint.
            require(edge.toColumns().containsAll(tables.get(edge.toTable()).primaryKey()),
                    path + ".toColumns", "Expected the complete parent key");
            boolean nullable = false;
            for (int j = 0; j < edge.fromColumns().size(); j++) {
                Column left = reference(from, edge.fromColumns().get(j), path + ".fromColumns");
                Column right = reference(to, edge.toColumns().get(j), path + ".toColumns");
                require(left.type().equals(right.type()), path, "Incompatible join types");
                nullable |= left.nullable();
            }
            require(required(edge.optional(), path + ".optional") == nullable,
                    path + ".optional", "Optionality must reflect nullable foreign keys");
        }
    }

    private static Map<String, Set<String>> inspectRoles(Security policy, Map<String, Map<String, Column>> columns,
                                                        Map<String, Relationship> edges) {
        Map<String, Set<String>> roleTables = new HashMap<>();
        nonempty(policy.roles(), "security.roles");
        for (int i = 0; i < policy.roles().size(); i++) {
            String path = "security.roles[" + i + "]";
            Role role = required(policy.roles().get(i), path);
            String name = text(role.role(), path + ".role");
            require(name.matches("[A-Z][A-Z0-9_]{0,62}"), path + ".role", "Invalid role name");
            require(!roleTables.containsKey(name), path + ".role", "Duplicate role");
            claim(role.scopeClaim(), path + ".scopeClaim");
            require(!role.scopeClaim().equals(policy.tenantClaim()), path + ".scopeClaim", "Scope claim must be distinct");
            require("DETAIL_AND_AGGREGATE".equals(role.mode()) || "AGGREGATE_ONLY".equals(role.mode()),
                    path + ".mode", "Invalid access mode");
            var grants = index(role.grants(), Grant::table, path + ".grants");
            for (int j = 0; j < role.grants().size(); j++) {
                checkGrant(role.grants().get(j), grants, columns, edges, policy.tenantColumn(),
                        path + ".grants[" + j + "]");
            }
            String groupingPath = path + ".allowedGroupings";
            if (!role.allowedGroupings().isEmpty()) {
                unique(role.allowedGroupings(), groupingPath);
            }
            for (String grouping : role.allowedGroupings()) {
                if ("month".equals(grouping)) {
                    boolean dated = grants.keySet().stream().flatMap(table -> columns.get(table).values().stream())
                            .anyMatch(col -> col.type().equals("DATE") && !col.sensitive());
                    require(dated, groupingPath, "Month grouping requires an authorized date");
                } else {
                    String[] pair = qualified(grouping, groupingPath);
                    reference(grants, pair[0], groupingPath);
                    Column column = reference(columns.get(pair[0]), pair[1], groupingPath);
                    require(!column.sensitive(), groupingPath, "A sensitive field cannot be a grouping");
                }
            }
            roleTables.put(name, grants.keySet());
        }
        return roleTables;
    }

    private static void checkGrant(Grant grant, Map<String, Grant> grants, Map<String, Map<String, Column>> columns,
                                   Map<String, Relationship> edges, String tenant, String path) {
        String current = grant.table();
        reference(columns, current, path + ".table");
        Set<String> visited = new HashSet<>();
        visited.add(current);
        for (String id : required(grant.via(), path + ".via")) {
            Relationship edge = reference(edges, id, path + ".via");
            if (current.equals(edge.fromTable())) {
                current = edge.toTable();
            } else {
                require(current.equals(edge.toTable()), path + ".via", "Disconnected scope path");
                current = edge.fromTable();
            }
            reference(grants, current, path + ".via");
            require(visited.add(current), path + ".via", "Cyclic scope path");
        }
        String key = path + ".scopeColumn";
        String[] pair = qualified(grant.scopeColumn(), key);
        require(pair[0].equals(current), key, "Scope column must belong to the path endpoint");
        Column column = reference(columns.get(current), pair[1], key);
        require(!tenant.equals(pair[1]) && column.type().equals("BIGINT") && !column.nullable() && column.sensitive(),
                key, "Expected a separate non-null sensitive BIGINT scope key");
    }

    private static String[] qualified(String name, String path) {
        String[] parts = text(name, path).split("\\.", -1);
        require(parts.length == 2, path, "Expected table.column");
        return parts;
    }

    private static void claim(String claim, String path) {
        require(CLAIM.matcher(text(claim, path)).matches(), path, "Invalid claim name");
    }

    static void checkAliases(Set<String> aliases, String term, List<String> synonyms, String path) {
        addAlias(aliases, term, path);
        for (String alias : synonyms) {
            addAlias(aliases, alias, path + ".synonyms");
        }
    }

    private static void addAlias(Set<String> aliases, String value, String path) {
        String normalized = text(value, path).strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        require(aliases.add(normalized), path, "Duplicate or ambiguous term");
    }

    static <T> Map<String, T> index(List<T> elements, Function<T, String> key, String path) {
        nonempty(elements, path);
        return indexEntries(elements, key, path);
    }

    private static <T> Map<String, T> indexEntries(List<T> elements, Function<T, String> key, String path) {
        Map<String, T> result = new HashMap<>();
        for (int i = 0; i < elements.size(); i++) {
            String location = path + "[" + i + "]";
            T item = required(elements.get(i), location);
            String name = key.apply(item);
            identifier(name, location);
            require(result.putIfAbsent(name, item) == null, location, "Duplicate identifier");
        }
        return result;
    }

    private static void identifier(String name, String path) {
        require(NAME.matcher(text(name, path)).matches(), path, "Invalid identifier");
    }

    static void unique(List<String> entries, String path) {
        nonempty(entries, path);
        Set<String> seen = new HashSet<>();
        for (String entry : entries) {
            require(seen.add(text(entry, path)), path, "Duplicate entry");
        }
    }

    static <T> T reference(Map<String, T> available, String name, String path) {
        T resolved = available.get(text(name, path));
        require(resolved != null, path, "Unknown or unauthorized reference");
        return resolved;
    }

    static void nonempty(List<?> values, String path) {
        require(values != null && !values.isEmpty(), path, "Expected a non-empty list");
    }

    static String text(String value, String path) {
        require(value != null && !value.isBlank(), path, "Expected non-blank text");
        return value;
    }

    static <T> T required(T value, String path) {
        require(value != null, path, "Required value is missing");
        return value;
    }

    static void require(boolean ok, String path, String message) {
        if (!ok) {
            throw CatalogException.invalid(path, message);
        }
    }
}
