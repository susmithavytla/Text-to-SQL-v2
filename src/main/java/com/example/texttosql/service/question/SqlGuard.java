package com.example.texttosql.service.question;

import com.example.texttosql.dto.ai.SqlCandidate;
import com.example.texttosql.entity.DomainCatalog.Relationship;
import com.example.texttosql.exception.Decision;

import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.*;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.*;

import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Accept only positively verified AST nodes. A fresh verifier per request tracks table aliases,
 * catalog obligations and typed binds. Neither model supplies the authorization policy.
 */
@Component
final class SqlGuard {
    ApprovedQuery check(SqlCandidate draft, QueryPlan plan) {
        try {
            String sql = draft.sql().strip();
            require(
                    sql.length() <= 8192
                            && sql.matches("[a-zA-Z0-9_.,():*+/<>=!\\s-]+")
                            && !sql.contains("--")
                            && !sql.contains("/*")
                            && !sql.contains("*/")
                            && !sql.contains("::"));
            int depth = 0;
            for (char c : sql.toCharArray()) {
                if (c == '(') require(++depth <= 16);
                if (c == ')') require(--depth >= 0);
            }
            require(depth == 0 && sql.split("\\s+").length <= 600);
            var statement = CCJSqlParserUtil.parse(sql);
            if (!(statement instanceof PlainSelect select)) throw Decision.invalidSql();
            return new Verifier(plan, draft.parameters()).check(select);
        } catch (Exception invalid) {
            // Parsing errors can contain SQL and bound values. Do not log or return them.
            throw Decision.invalidSql();
        }
    }

    private static final class Verifier {
        final QueryPlan plan;
        final Map<String, String> aliases = new LinkedHashMap<>();
        final Set<String> joined = new HashSet<>();
        final Set<String> leftJoined = new HashSet<>();
        final List<QueryPlan.Condition> remaining;
        final Map<String, Object> values = new LinkedHashMap<>();
        final Set<String> used = new HashSet<>();
        final Set<String> outputNames = new HashSet<>();
        String aggregateAlias;

        Verifier(QueryPlan plan, List<SqlCandidate.Binding> bindings) {
            this.plan = plan;
            remaining = new ArrayList<>(plan.conditions);
            require(bindings.size() <= 100);
            for (var p : bindings) {
                require(p.name().matches("[a-z][a-z0-9_]{0,31}") && p.value().length() <= 128);
                Object typed =
                        switch (p.type()) {
                            case "DATE" -> LocalDate.parse(p.value());
                            case "INTEGER" -> Integer.valueOf(p.value());
                            case "TEXT" -> p.value();
                            default -> throw Decision.invalidSql();
                        };
                require(values.putIfAbsent(p.name(), typed) == null);
            }
        }

        ApprovedQuery check(PlainSelect select) {
            String base = table(select.getFromItem());
            require(base.equals(plan.derived ? plan.ratioAnchor : plan.intent.table()));
            StringBuilder from = new StringBuilder(" FROM ").append(select.getFromItem());
            if (select.getJoins() != null)
                for (Join join : select.getJoins()) {
                    join(join);
                    from.append(" ").append(join);
                }
            require(joined.equals(plan.joins.keySet()) && aliases.size() == plan.tables.size());
            if (select.getWhere() != null) {
                predicates(select.getWhere(), null, null);
                from.append(" WHERE ").append(select.getWhere());
            }
            require(remaining.isEmpty());
            var projections = new ProjectionGuard(plan, this::column);
            var items = select.getSelectItems();
            require(!items.isEmpty() && items.size() <= 36);
            for (var item : items) {
                String alias = item.getAlias() == null ? null : id(item.getAlias().getName());
                if (alias != null) {
                    require(outputNames.add(alias));
                    require(
                            item.getAlias()
                                    .toString()
                                    .strip()
                                    .equalsIgnoreCase(
                                            (item.getAlias().isUseAs() ? "AS " : "") + alias));
                }
                same(item.toString(), item.getExpression() + aliasText(item.getAlias()));
            }
            projections.check(items, select.getHaving());
            if (plan.aggregate && items.get(items.size() - 1).getAlias() != null)
                aggregateAlias = id(items.get(items.size() - 1).getAlias().getName());
            var groups = new ArrayList<String>();
            if (select.getGroupBy() != null) {
                var expressions = select.getGroupBy().getGroupByExpressionList();
                for (var e : expressions) groups.add(column((Expression) e));
                from.append(" GROUP BY ")
                        .append(
                                expressions.stream()
                                        .map(Object::toString)
                                        .collect(Collectors.joining(", ")));
            }
            projections.grouping(groups);
            if (select.getHaving() != null) from.append(" HAVING ").append(select.getHaving());
            var ordering = select.getOrderByElements();
            if (ordering != null) {
                var ordered = new StringJoiner(", ");
                var tieBreakers = new HashSet<String>();
                for (int n = 0; n < ordering.size(); n++) {
                    var order = ordering.get(n);
                    String expr = order.getExpression().toString();
                    if (n == 0 && plan.aggregate && plan.intent.sort() != null) {
                        require(aggregateAlias != null && aggregateAlias.equalsIgnoreCase(expr));
                    } else {
                        var field = column(order.getExpression());
                        require(
                                (plan.aggregate ? plan.intent.groupBy() : plan.intent.fields())
                                        .contains(field));
                        if (plan.aggregate && plan.intent.limit() != null)
                            require(order.isAsc() && tieBreakers.add(field));
                    }
                    if (n == 0 && plan.intent.sort() != null)
                        require((order.isAsc() ? "ASC" : "DESC").equals(plan.intent.sort()));
                    String rendered =
                            expr
                                    + (order.isAscDescPresent()
                                            ? order.isAsc() ? " ASC" : " DESC"
                                            : "");
                    same(rendered, order.toString());
                    ordered.add(rendered);
                }
                if (plan.aggregate && plan.intent.limit() != null)
                    require(tieBreakers.containsAll(plan.intent.groupBy()));
                from.append(" ORDER BY ").append(ordered);
            } else require(plan.intent.sort() == null);
            if (select.getLimit() != null) {
                var count = select.getLimit().getRowCount();
                require(plan.intent.limit() != null && plan.intent.limit().equals(bind(count)));
                from.append(" LIMIT ").append(count);
            } else require(plan.intent.limit() == null);
            require(used.equals(values.keySet()));
            // Rebuild the statement solely from checked clauses. Reject all other SQL extensions.
            String approved =
                    "SELECT "
                            + items.stream().map(Object::toString).collect(Collectors.joining(", "))
                            + from;
            same(approved, select.toString());
            return new ApprovedQuery(
                    approved,
                    values,
                    ApprovedQuery.scopedRelations(plan.catalog, plan.role, plan.tables.keySet()));
        }

        String table(FromItem item) {
            if (!(item instanceof Table t)) throw Decision.invalidSql();
            String name = id(t.getName());
            require(
                    plan.catalog.schema().equals(id(t.getSchemaName()))
                            && plan.tables.containsKey(name));
            String alias = t.getAlias() == null ? name : id(t.getAlias().getName());
            require(!aliases.containsValue(name) && aliases.putIfAbsent(alias, name) == null);
            same(t.toString(), plan.catalog.schema() + "." + name + aliasText(t.getAlias()));
            return name;
        }

        String column(Expression expression) {
            if (!(expression instanceof Column c)) throw Decision.invalidSql();
            String alias = id(c.getTable().getName());
            String field = id(c.getColumnName());
            same(c.toString(), alias + "." + field);
            require(aliases.containsKey(alias));
            return aliases.get(alias) + "." + field;
        }

        void join(Join join) {
            String right = table(join.getRightItem());
            require(join.getOnExpressions().size() == 1);
            var on = join.getOnExpressions().iterator().next();
            String type =
                    join.isLeft()
                            ? join.isOuter() ? "LEFT OUTER " : "LEFT "
                            : join.isInner() ? "INNER " : "";
            same(join.toString(), type + "JOIN " + join.getRightItem() + " ON " + on);
            if (join.isLeft()) leftJoined.add(right);
            if (plan.derived) require(join.isLeft());
            if (plan.temporal) require(join.isLeft() == right.equals(plan.source.eventTable()));
            var keys = new HashSet<Set<String>>();
            predicates(on, right, keys);
            var matches =
                    plan.joins.values().stream()
                            .filter(
                                    edge ->
                                            right.equals(edge.fromTable())
                                                    || right.equals(edge.toTable()))
                            .filter(edge -> keyPairs(edge).equals(keys))
                            .toList();
            require(matches.size() == 1 && joined.add(matches.get(0).id()));
        }

        Set<Set<String>> keyPairs(Relationship edge) {
            var pairs = new HashSet<Set<String>>();
            for (int i = 0; i < edge.fromColumns().size(); i++)
                pairs.add(
                        Set.of(
                                edge.fromTable() + "." + edge.fromColumns().get(i),
                                edge.toTable() + "." + edge.toColumns().get(i)));
            return pairs;
        }

        void predicates(Expression expression, String right, Set<Set<String>> keys) {
            // jOOQ encloses compound ON and WHERE predicates in parentheses.
            if (expression instanceof ParenthesedExpressionList<?> group) {
                require(group.size() == 1 && group.get(0) instanceof AndExpression);
                same(group.toString(), "(" + group.get(0) + ")");
                predicates(group.get(0), right, keys);
                return;
            }
            if (expression instanceof AndExpression and) {
                same(
                        expression.toString(),
                        and.getLeftExpression() + " AND " + and.getRightExpression());
                predicates(and.getLeftExpression(), right, keys);
                predicates(and.getRightExpression(), right, keys);
                return;
            }
            String field, op;
            List<String> arguments = new ArrayList<>();
            if (expression instanceof IsNullExpression test) {
                field = column(test.getLeftExpression());
                op = test.isNot() ? "IS_NOT_NULL" : "IS_NULL";
                same(expression.toString(), test.getLeftExpression() + " " + op.replace('_', ' '));
            } else if (expression instanceof InExpression in) {
                // JSqlParser 5.3 can attach subsequent AND terms to the right side of IN.
                // Validate each term and require the leftmost node to be a list of binds.
                Expression tail = in.getRightExpression();
                same(expression.toString(), in.getLeftExpression() + " IN " + tail);
                while (tail instanceof AndExpression and) {
                    same(
                            tail.toString(),
                            and.getLeftExpression() + " AND " + and.getRightExpression());
                    predicates(and.getRightExpression(), right, keys);
                    tail = and.getLeftExpression();
                }
                if (!(tail instanceof ExpressionList<?> list)) throw Decision.invalidSql();
                field = column(in.getLeftExpression());
                op = "IN";
                for (Expression value : list) arguments.add(argument(field, value));
                require(!arguments.isEmpty());
                same(
                        tail.toString(),
                        "("
                                + list.stream()
                                        .map(Object::toString)
                                        .collect(Collectors.joining(", "))
                                + ")");
            } else if (expression instanceof BinaryExpression binary) {
                field = column(binary.getLeftExpression());
                String token = binary.getStringExpression();
                op =
                        switch (token) {
                            case "=" -> "EQ";
                            case "<>", "!=" -> "NE";
                            case ">" -> "GT";
                            case ">=" -> "GTE";
                            case "<" -> "LT";
                            case "<=" -> "LTE";
                            default -> throw Decision.invalidSql();
                        };
                same(
                        expression.toString(),
                        binary.getLeftExpression()
                                + " "
                                + token
                                + " "
                                + binary.getRightExpression());
                if (binary.getRightExpression() instanceof Column) {
                    require(
                            keys != null
                                    && op.equals("EQ")
                                    && keys.add(
                                            Set.of(field, column(binary.getRightExpression()))));
                    return;
                }
                arguments.add(argument(field, binary.getRightExpression()));
            } else throw Decision.invalidSql();
            String table = field.substring(0, field.indexOf('.'));
            require(right == null ? !leftJoined.contains(table) : right.equals(table));
            // In an ordinary report, a required filter on a LEFT JOIN's optional side
            // would preserve nonmatching base rows instead of restricting the result.
            if (leftJoined.contains(table)) require(plan.derived || plan.temporal);
            require(remaining.remove(new QueryPlan.Condition(field, op, arguments)));
        }

        String argument(String field, Expression value) {
            Object typed = bind(value);
            String type = plan.visible(field).type();
            if (type.equals("DATE")) require(typed instanceof LocalDate);
            else if (type.equals("INTEGER") || type.equals("BIGINT"))
                require(typed instanceof Integer);
            else
                require(
                        typed instanceof String
                                && (type.equals("TEXT") || type.startsWith("VARCHAR(")));
            return typed.toString();
        }

        Object bind(Expression expression) {
            if (!(expression instanceof JdbcNamedParameter p)) throw Decision.invalidSql();
            require(p.toString().equals(":" + p.getName()) && values.containsKey(p.getName()));
            used.add(p.getName());
            return values.get(p.getName());
        }
    }

    private static String aliasText(Alias alias) {
        return alias == null ? "" : (alias.isUseAs() ? " AS " : " ") + id(alias.getName());
    }

    private static String id(String name) {
        require(name != null && name.matches("[a-zA-Z][a-zA-Z0-9_]{0,62}"));
        return name.toLowerCase(Locale.ROOT);
    }

    static void same(String a, String b) {
        require(
                a.strip()
                        .replaceAll("\\s+", " ")
                        .equalsIgnoreCase(b.strip().replaceAll("\\s+", " ")));
    }

    static void require(boolean valid) {
        if (!valid) throw Decision.invalidSql();
    }
}
