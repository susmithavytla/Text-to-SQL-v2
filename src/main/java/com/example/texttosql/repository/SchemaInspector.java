package com.example.texttosql.repository;

import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.CatalogException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Component
public class SchemaInspector {
    private static final Logger log = LoggerFactory.getLogger(SchemaInspector.class);

    private static final String COLUMNS = """
            SELECT t.relname, a.attname, a.attnotnull,
                   pg_catalog.format_type(a.atttypid, a.atttypmod) AS column_type
            FROM pg_catalog.pg_class t
            JOIN pg_catalog.pg_namespace n ON n.oid = t.relnamespace
            JOIN pg_catalog.pg_attribute a ON a.attrelid = t.oid
            WHERE n.nspname = :schema AND t.relname IN (:tables)
              AND t.relkind IN ('r', 'p') AND a.attnum > 0 AND NOT a.attisdropped
            """;

    // Match both ends of each constraint by ordinal position. Individual column matches
    // cannot prove that the tenant and ownership columns belong to the same foreign key.
    private static final String KEYS = """
            SELECT t.relname AS source_table, dest.relname AS target_table,
                   array_agg(src.attname::text ORDER BY k.pos) AS source_columns,
                   array_agg(ref.attname::text ORDER BY k.pos) AS target_columns
            FROM pg_catalog.pg_constraint c
            JOIN pg_catalog.pg_class t ON t.oid = c.conrelid
            JOIN pg_catalog.pg_namespace n ON n.oid = t.relnamespace
            CROSS JOIN LATERAL pg_catalog.generate_subscripts(c.conkey, 1) AS k(pos)
            JOIN pg_catalog.pg_attribute src
              ON src.attrelid = t.oid AND src.attnum = c.conkey[k.pos]
            LEFT JOIN pg_catalog.pg_class dest ON dest.oid = c.confrelid
            LEFT JOIN pg_catalog.pg_attribute ref
              ON ref.attrelid = dest.oid AND ref.attnum = c.confkey[k.pos]
            WHERE n.nspname = :schema AND t.relname IN (:tables)
              AND c.convalidated
              AND (c.contype = 'p' OR (c.contype = 'f' AND dest.relnamespace = n.oid))
            GROUP BY c.oid, t.relname, dest.relname
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public SchemaInspector(JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
    }

    public void verify(DomainCatalog catalog) {
        log.debug("Comparing declared tables and keys with PostgreSQL");
        var tables = catalog.tables().stream().map(DomainCatalog.Table::name).toList();
        var parameters = Map.of("schema", catalog.schema(), "tables", tables);
        Map<String, Map<String, PhysicalColumn>> columns = new HashMap<>();
        Map<String, List<String>> primaryKeys = new HashMap<>();
        Set<ForeignKey> foreignKeys = new HashSet<>();

        jdbc.query(COLUMNS, parameters, rs -> {
            String type = rs.getString("column_type").toUpperCase(Locale.ROOT)
                    .replace("CHARACTER VARYING", "VARCHAR");
            columns.computeIfAbsent(rs.getString("relname"), ignored -> new HashMap<>())
                    .put(rs.getString("attname"), new PhysicalColumn(type, !rs.getBoolean("attnotnull")));
        });
        jdbc.query(KEYS, parameters, rs -> {
            String source = rs.getString("source_table");
            String target = rs.getString("target_table");
            var sourceColumns = List.of((String[]) rs.getArray("source_columns").getArray());
            if (target == null) {
                primaryKeys.put(source, sourceColumns);
            } else {
                var targetColumns = List.of((String[]) rs.getArray("target_columns").getArray());
                foreignKeys.add(new ForeignKey(source, sourceColumns, target, targetColumns));
            }
        });

        for (int i = 0; i < catalog.tables().size(); i++) {
            var table = catalog.tables().get(i);
            String path = "tables[" + i + "]";
            var actual = columns.get(table.name());
            if (actual == null) {
                throw CatalogException.invalid(path + ".name", "Table not found in the selected schema.");
            }
            if (!table.primaryKey().equals(primaryKeys.get(table.name()))) {
                throw CatalogException.invalid(path + ".primaryKey", "Primary key columns or order differ.");
            }
            verifyColumns(table, actual, path);
        }

        for (int i = 0; i < catalog.relationships().size(); i++) {
            var join = catalog.relationships().get(i);
            String path = "relationships[" + i + "]";
            var key = new ForeignKey(join.fromTable(), join.fromColumns(), join.toTable(), join.toColumns());
            if (!foreignKeys.contains(key)) {
                throw CatalogException.invalid(path, "Join must match one complete physical foreign key.");
            }
            var source = columns.get(join.fromTable());
            boolean optional = join.fromColumns().stream().anyMatch(name -> source.get(name).nullable());
            if (!Boolean.valueOf(optional).equals(join.optional())) {
                throw CatalogException.invalid(path + ".optional", "Optionality differs from the foreign key.");
            }
        }
        log.debug("Verified {} tables and {} relationships against PostgreSQL metadata",
                tables.size(), catalog.relationships().size());
    }

    private static void verifyColumns(DomainCatalog.Table table, Map<String, PhysicalColumn> actual, String parent) {
        for (int i = 0; i < table.columns().size(); i++) {
            var column = table.columns().get(i);
            String path = parent + ".columns[" + i + "]";
            var physical = actual.get(column.name());
            if (physical == null) {
                throw CatalogException.invalid(path + ".name", "Column not found in the selected table.");
            }
            if (!physical.type().equals(column.type())) {
                throw CatalogException.invalid(path + ".type", "Column type or size differs from the database.");
            }
            if (!Boolean.valueOf(physical.nullable()).equals(column.nullable())) {
                throw CatalogException.invalid(path + ".nullable", "Column nullability differs from the database.");
            }
        }
    }

    private record PhysicalColumn(String type, boolean nullable) {}

    private record ForeignKey(String source, List<String> sourceColumns, String target, List<String> targetColumns) {}
}
