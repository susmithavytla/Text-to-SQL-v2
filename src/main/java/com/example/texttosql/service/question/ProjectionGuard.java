package com.example.texttosql.service.question;

import static com.example.texttosql.service.question.SqlGuard.require;
import static com.example.texttosql.service.question.SqlGuard.same;

import com.example.texttosql.exception.Decision;

import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.statement.select.SelectItem;

import java.util.*;
import java.util.stream.Collectors;

/** The role controls row detail and grouping. Even expressions cannot read arbitrary columns. */
final class ProjectionGuard {
    private final QueryPlan plan;
    private final java.util.function.Function<Expression, String> resolve;
    private final Set<String> grain = new HashSet<>();

    ProjectionGuard(QueryPlan plan, java.util.function.Function<Expression, String> resolve) {
        this.plan = plan;
        this.resolve = resolve;
    }

    void check(List<SelectItem<?>> items, Expression having) {
        var intent = plan.intent;
        if (!plan.temporal && !plan.derived) {
            require(having == null);
            var fields = plan.aggregate ? intent.groupBy() : intent.fields();
            require(items.size() == fields.size() + (plan.aggregate ? 1 : 0));
            for (int i = 0; i < fields.size(); i++)
                require(fields.get(i).equals(resolve.apply(items.get(i).getExpression())));
            if (plan.aggregate) {
                var value = items.get(fields.size()).getExpression();
                if (intent.operation().equals("COUNT")) same("COUNT(*)", value.toString());
                else {
                    if (is(value, "COALESCE")) {
                        var args = arguments(value, "COALESCE", 2);
                        same("0", args.get(1).toString());
                        value = args.get(0);
                    }
                    var arg = arguments(value, "SUM", 1).get(0);
                    require(
                            resolve.apply(arg)
                                    .equals(plan.source.table() + "." + plan.source.valueColumn()));
                }
            }
            grain.addAll(intent.groupBy());
            return;
        }
        if (plan.derived) {
            require(having == null && items.size() == 4);
            verifyRatio(items);
            grain.addAll(intent.fields());
        } else {
            require(items.size() == intent.fields().size() + 1);
            for (int n = 0; n < intent.fields().size(); n++)
                require(intent.fields().get(n).equals(resolve.apply(items.get(n).getExpression())));
            var expression = items.get(items.size() - 1).getExpression();
            grain.addAll(intent.fields());
            grain.add(verifyBalance(expression));
            plan.source.grain().forEach(c -> grain.add(plan.source.table() + "." + c));
            if (plan.metric.category().equals("CLASSIFICATION")) {
                require(having != null);
                String operator =
                        switch (plan.metric.compareToZero()) {
                            case "EQ" -> "=";
                            case "NE" -> "<>";
                            case "GT" -> ">";
                            case "GTE" -> ">=";
                            case "LT" -> "<";
                            case "LTE" -> "<=";
                            default -> throw Decision.invalidSql();
                        };
                same(having.toString(), expression + " " + operator + " 0");
            } else require(having == null);
        }
    }

    void grouping(List<String> groups) {
        require(groups.size() == grain.size() && grain.equals(new HashSet<>(groups)));
    }

    // Validate the complete formula tree. An allowlist of arithmetic tokens alone would
    // also admit a reversed comparison, a scaled numerator or an unguarded division.
    private void verifyRatio(List<SelectItem<?>> items) {
        Expression actual = items.get(0).getExpression();
        Expression denominator = items.get(1).getExpression();
        require(resolve.apply(denominator).equals(plan.intent.fields().get(0)));
        boolean count = "COUNT".equals(plan.source.aggregation());
        Expression measure = count ? arguments(actual, "COUNT", 1).get(0) : sumOrZero(actual);
        String expected = count ? plan.source.dateColumn() : plan.source.valueColumn();
        require(resolve.apply(measure).equals(plan.source.table() + "." + expected));

        Expression percent = items.get(2).getExpression();
        boolean guarded = percent instanceof CaseExpression;
        if (guarded) percent = whenPositive(percent, denominator);
        var rounded = arguments(percent, "ROUND", 2);
        same("2", rounded.get(1).toString());
        var ratio = binary(rounded.get(0), "/");
        var numerator = binary(ratio.getLeftExpression(), "*");
        require(Set.of("100", "100.0").contains(numerator.getLeftExpression().toString()));
        same(actual.toString(), numerator.getRightExpression().toString());
        var divisor = ratio.getRightExpression();
        if (is(divisor, "NULLIF")) {
            var guardedDivisor = arguments(divisor, "NULLIF", 2);
            same("0", guardedDivisor.get(1).toString());
            divisor = guardedDivisor.get(0);
        } else require(guarded);
        same(denominator.toString(), divisor.toString());

        var outcome = binary(whenPositive(items.get(3).getExpression(), denominator), ">=");
        same(actual.toString(), outcome.getLeftExpression().toString());
        same(denominator.toString(), outcome.getRightExpression().toString());
    }

    private static Expression whenPositive(Expression expression, Expression denominator) {
        if (!(expression instanceof CaseExpression choice)) throw Decision.invalidSql();
        require(choice.getWhenClauses().size() == 1);
        var clause = choice.getWhenClauses().get(0);
        var test = binary(clause.getWhenExpression(), ">");
        same(denominator.toString(), test.getLeftExpression().toString());
        same("0", test.getRightExpression().toString());
        same(choice.toString(), "CASE WHEN " + test + " THEN " + clause.getThenExpression() + " END");
        return clause.getThenExpression();
    }

    private String verifyBalance(Expression expression) {
        var maximum = arguments(expression, "GREATEST", 2);
        same("0", maximum.get(1).toString());
        var difference = binary(maximum.get(0), "-");
        String base = resolve.apply(difference.getLeftExpression());
        String event = resolve.apply(sumOrZero(difference.getRightExpression()));
        require(base.equals(uniqueMeasure(plan.source.table())));
        require(event.equals(uniqueMeasure(plan.source.eventTable())));
        return base;
    }

    // The temporal metadata does not choose between multiple numeric measures.
    // Refuse an ambiguous table instead of letting the draft pick an arbitrary one.
    private String uniqueMeasure(String table) {
        var measures = plan.tables.get(table).columns().stream()
                .filter(c -> Boolean.FALSE.equals(c.sensitive()) && c.type().startsWith("NUMERIC("))
                .toList();
        require(measures.size() == 1);
        return table + "." + measures.get(0).name();
    }

    private static Expression sumOrZero(Expression expression) {
        var args = arguments(expression, "COALESCE", 2);
        same("0", args.get(1).toString());
        return arguments(args.get(0), "SUM", 1).get(0);
    }

    private static BinaryExpression binary(Expression expression, String operator) {
        if (!(expression instanceof BinaryExpression binary)) throw Decision.invalidSql();
        require(binary.getStringExpression().equals(operator));
        same(binary.toString(), binary.getLeftExpression() + " " + operator + " " + binary.getRightExpression());
        return binary;
    }

    private static boolean is(Expression expression, String name) {
        return expression instanceof Function f && f.getName().equalsIgnoreCase(name);
    }

    private static List<Expression> arguments(Expression expression, String name, int count) {
        require(is(expression, name));
        var parameters = ((Function) expression).getParameters();
        require(parameters != null && parameters.size() == count);
        same(
                expression.toString(),
                name
                        + "("
                        + parameters.stream()
                                .map(Object::toString)
                                .collect(Collectors.joining(", "))
                        + ")");
        return new ArrayList<>(parameters);
    }
}
