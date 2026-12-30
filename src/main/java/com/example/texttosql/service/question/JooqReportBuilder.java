package com.example.texttosql.service.question;

import com.example.texttosql.dto.ai.SqlCandidate;
import com.example.texttosql.exception.Decision;
import org.jooq.*;
import org.jooq.conf.*;
import org.jooq.impl.DSL;

import java.util.*;

/** One compiler per validated request. No connection, raw SQL input or shared bind state. */
final class JooqReportBuilder {
    private final QueryPlan plan;
    private final List<SqlCandidate.Binding> bindings = new ArrayList<>();
    private final DSLContext db = DSL.using(SQLDialect.POSTGRES, new Settings()
            .withRenderQuotedNames(RenderQuotedNames.NEVER)
            .withParamCastMode(ParamCastMode.NEVER)
            .withRenderKeywordCase(RenderKeywordCase.UPPER));

    private JooqReportBuilder(QueryPlan plan) {
        this.plan = plan;
    }

    static SqlCandidate build(QueryPlan plan) {
        return new JooqReportBuilder(plan).compile();
    }

    private SqlCandidate compile() {
        var i = plan.intent;
        var query = db.selectQuery();
        if (plan.derived) ratio(query);
        else {
            var fields = plan.aggregate ? i.groupBy() : i.fields();
            fields.forEach(f -> query.addSelect(column(f)));
            if (plan.aggregate) {
                query.addSelect(aggregate(i.operation()).as("total"));
                fields.forEach(f -> query.addGroupBy(column(f)));
            }
            if (plan.temporal) balance(query);
            if (i.sort() != null) {
                Field<?> first = plan.aggregate ? DSL.field(DSL.name("total")) : column(fields.get(0));
                query.addOrderBy("DESC".equals(i.sort()) ? first.desc() : first.asc());
            }
            if (!plan.aggregate || i.sort() != null) {
                for (int n = !plan.aggregate && i.sort() != null ? 1 : 0; n < fields.size(); n++)
                    query.addOrderBy(!plan.aggregate && "DESC".equals(i.sort())
                            ? column(fields.get(n)).desc() : column(fields.get(n)).asc());
            }
        }
        relations(query);
        QueryPart statement = query;
        if (i.limit() != null)
            statement = DSL.sql("{0} LIMIT {1}", query, bind("INTEGER", i.limit().toString()));
        return new SqlCandidate(db.renderNamedParams(statement), bindings);
    }

    private void relations(SelectQuery<?> query) {
        String root = plan.derived ? plan.ratioAnchor : plan.intent.table();
        query.addFrom(table(root));
        var seen = new HashSet<>(Set.of(root));
        var pending = new ArrayList<>(plan.conditions);
        // Place IN last to avoid ambiguous AND precedence in third-party SQL parsers.
        pending.sort(java.util.Comparator.comparing(c -> c.op().equals("IN")));
        while (seen.size() < plan.tables.size()) {
            var edge = plan.joins.values().stream()
                    .filter(e -> seen.contains(e.fromTable()) != seen.contains(e.toTable()))
                    .findFirst().orElseThrow(Decision::invalidPlan);
            String next = seen.contains(edge.fromTable()) ? edge.toTable() : edge.fromTable();
            var on = new ArrayList<Condition>();
            for (int n = 0; n < edge.fromColumns().size(); n++) {
                on.add(column(edge.fromTable() + "." + edge.fromColumns().get(n))
                        .eq(column(edge.toTable() + "." + edge.toColumns().get(n))));
            }
            boolean optional = plan.derived || (plan.temporal && next.equals(plan.source.eventTable()));
            if (optional) {
                for (var it = pending.iterator(); it.hasNext();) {
                    var c = it.next();
                    if (c.column().startsWith(next + ".")) {
                        on.add(predicate(c));
                        it.remove();
                    }
                }
            }
            query.addJoin(table(next), optional ? JoinType.LEFT_OUTER_JOIN : JoinType.JOIN, DSL.and(on));
            seen.add(next);
        }
        pending.forEach(c -> query.addConditions(predicate(c)));
    }

    private Table<?> table(String name) {
        return DSL.table(DSL.name(plan.catalog.schema(), name));
    }

    private static Field<Object> column(String key) {
        int dot = key.indexOf('.');
        return DSL.field(DSL.name(key.substring(0, dot), key.substring(dot + 1)));
    }

    private Field<Object> bind(String type, String value) {
        String name = "p" + bindings.size();
        bindings.add(new SqlCandidate.Binding(name, type, value));
        return DSL.param(name, Object.class);
    }

    private Condition predicate(QueryPlan.Condition c) {
        var field = column(c.column());
        String type = switch (plan.visible(c.column()).type()) {
            case "DATE" -> "DATE";
            case "INTEGER", "BIGINT" -> "INTEGER";
            default -> "TEXT";
        };
        var args = c.values().stream().map(v -> bind(type, v)).toArray(Field<?>[]::new);
        return switch (c.op()) {
            case "IS_NULL" -> field.isNull();
            case "IS_NOT_NULL" -> field.isNotNull();
            case "IN" -> field.in(args);
            default -> field.compare(comparison(c.op()), args[0].coerce(Object.class));
        };
    }

    private static org.jooq.Comparator comparison(String op) {
        return switch (op) {
            case "EQ" -> org.jooq.Comparator.EQUALS;
            case "NE" -> org.jooq.Comparator.NOT_EQUALS;
            case "GT" -> org.jooq.Comparator.GREATER;
            case "GTE" -> org.jooq.Comparator.GREATER_OR_EQUAL;
            case "LT" -> org.jooq.Comparator.LESS;
            case "LTE" -> org.jooq.Comparator.LESS_OR_EQUAL;
            default -> throw Decision.invalidPlan();
        };
    }

    // Fixed expression templates use QueryParts only. Their shape is checked by ProjectionGuard.
    private Field<?> aggregate(String operation) {
        var s = plan.source;
        if ("COUNT".equals(operation))
            return plan.derived ? DSL.count(column(s.table() + "." + s.dateColumn())) : DSL.count();
        return sum(s.table() + "." + s.valueColumn());
    }

    private Field<?> sum(String key) {
        return DSL.field("COALESCE(SUM({0}), 0)", column(key));
    }

    private void ratio(SelectQuery<?> query) {
        var actual = aggregate(plan.source.aggregation());
        var goal = column(plan.intent.fields().get(0));
        query.addSelect(actual.as("actual"), goal.as("target"),
                DSL.field("CASE WHEN {0} > 0 THEN ROUND(100.0 * {1} / {0}, 2) END", goal, actual).as("percent_met"),
                DSL.field("CASE WHEN {0} > 0 THEN {1} >= {0} END", goal, actual).as("met"));
        query.addGroupBy(goal);
    }

    private String measure(String table) {
        var measures = plan.tables.get(table).columns().stream()
                .filter(c -> Boolean.FALSE.equals(c.sensitive()) && c.type().startsWith("NUMERIC(")).toList();
        if (measures.size() != 1) throw Decision.invalidPlan();
        return table + "." + measures.get(0).name();
    }

    private void balance(SelectQuery<?> query) {
        String base = measure(plan.source.table());
        var remaining = DSL.field("GREATEST({0} - {1}, 0)", column(base), sum(measure(plan.source.eventTable())));
        query.addSelect(remaining.as("remaining"));
        var keys = new LinkedHashSet<>(plan.intent.fields());
        keys.add(base);
        plan.source.grain().forEach(k -> keys.add(plan.source.table() + "." + k));
        keys.forEach(k -> query.addGroupBy(column(k)));
        if ("CLASSIFICATION".equals(plan.metric.category()))
            query.addHaving(remaining.compare(comparison(plan.metric.compareToZero()), DSL.inline(0).coerce(Object.class)));
    }
}
