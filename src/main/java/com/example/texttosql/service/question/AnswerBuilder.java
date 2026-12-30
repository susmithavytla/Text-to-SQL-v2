package com.example.texttosql.service.question;

import static com.example.texttosql.dto.QuestionResponse.*;

import com.example.texttosql.dto.QueryResult;
import com.example.texttosql.dto.QuestionResponse;
import com.example.texttosql.exception.Decision;

import java.math.BigDecimal;
import java.util.*;

/** Derive summaries and evidence from the authorized result. No row data goes to a model. */
final class AnswerBuilder {
    private AnswerBuilder() {}

    static Score score(
            double value, Map<String, Double> factors, List<String> reasons, String description) {
        double scaled = Math.round(value * 100.0) / 100.0;
        return new Score(
                scaled,
                scaled >= 0.9 ? "HIGH" : scaled >= 0.75 ? "MEDIUM" : "LOW",
                factors,
                reasons,
                description);
    }

    static Score confidence(QuestionEvidence evidence) {
        double naming = evidence.metricNamed() ? 1.0 : 0.6;
        double period = evidence.periodVerified() ? 1.0 : 0.7;
        return score(
                0.35 * naming + 0.15 * period + 0.15 + 0.20 + 0.15,
                Map.of("metricEvidence", naming, "periodEvidence", period,
                        "metadata", 1.0, "validatedSql", 1.0, "execution", 1.0),
                List.of(evidence.metricNamed() ? "CATALOG_TERM_MATCH" : "INFERRED_TERM",
                        evidence.periodVerified() ? "PERIOD_CHECKED_OR_ABSENT" : "INFERRED_PERIOD",
                        "METADATA_VERIFIED", "SQL_APPROVED", "QUERY_COMPLETED"),
                "The score combines wording evidence with metadata, SQL and execution checks."
                        + " It does not estimate a probability of correctness.");
    }

    static Score relevance(QuestionEvidence evidence, QueryResult result, boolean unavailable) {
        double metric = evidence.metricNamed() ? 1.0 : 0.8;
        double grouping = evidence.groupingNamed() ? 1.0 : 0.8;
        double period = evidence.periodVerified() ? 1.0 : 0.8;
        double coverage = unavailable ? 0 : result.truncated() ? 0.25 : 1;
        var reasons = new ArrayList<String>();
        reasons.add(unavailable ? "CALCULATION_UNAVAILABLE"
                : result.truncated() ? "ROW_LIMIT" : result.rowCount() == 0 ? "EMPTY_RESULT"
                : "REQUEST_MATCHED");
        if (!evidence.metricNamed()) reasons.add("INFERRED_TERM");
        if (!evidence.groupingNamed()) reasons.add("INFERRED_GROUPING");
        if (!evidence.periodVerified()) reasons.add("INFERRED_PERIOD");
        return score(
                0.35 * metric + 0.20 * grouping + 0.25 * period + 0.20 * coverage,
                Map.of("metric", metric, "grouping", grouping,
                        "filtersAndPeriod", period, "coverage", coverage),
                List.copyOf(reasons),
                "Compare the interpreted metric, grouping and period with your question."
                        + " Coverage falls for truncated or unavailable results.");
    }

    static String rationale(QueryPlan plan) {
        var intent = plan.intent;
        var text = new StringBuilder("Used ").append(String.join(", ", plan.tables.keySet()))
                .append(" for ").append(plan.label()).append(". ");
        if (!plan.joins.isEmpty())
            text.append("Joined on the full keys of ")
                    .append(String.join(", ", plan.joins.keySet())).append(". ");
        if (!plan.conditions.isEmpty())
            text.append("Filters applied to ").append(String.join(", ", plan.conditions.stream()
                    .map(QueryPlan.Condition::column).distinct().toList())).append(". ");
        if (plan.hasPeriod()) text.append(plan.period()).append(". ");
        if (!intent.groupBy().isEmpty())
            text.append("Grouped by ").append(String.join(", ", intent.groupBy())).append(". ");
        if (intent.limit() != null)
            text.append("Requested at most ").append(intent.limit()).append(" rows. ");
        return text.append(plan.meaning()).toString().strip();
    }

    static String summary(QueryPlan plan, QueryResult result) {
        if (result.rowCount() == 0)
            return "No matching records were found in your authorized scope.";
        var first = result.rows().get(0);
        if (plan.aggregate && first.size() == 1)
            return plan.label()
                    + " ("
                    + plan.intent.operation().toLowerCase(Locale.ROOT)
                    + ") came to "
                    + number(first.get(0))
                    + ".";
        if (plan.aggregate || plan.derived) {
            var values = new StringJoiner(", ");
            for (int i = 0; i < first.size(); i++) {
                values.add(
                        result.columns().get(i).replace('_', ' ') + " = " + number(first.get(i)));
            }
            return (result.rowCount() == 1
                            ? "For " + plan.label()
                            : "First of " + result.rowCount() + " groups shown")
                    + ", "
                    + values
                    + ".";
        }
        return "Showing "
                + result.rowCount()
                + (result.rowCount() == 1 ? " matching record" : " matching records")
                + " in your authorized scope.";
    }

    private static String number(Object n) {
        return n instanceof BigDecimal b
                ? b.stripTrailingZeros().toPlainString()
                : Objects.toString(n, "unavailable");
    }

    static QuestionResponse stopped(
            String id,
            String model,
            String domain,
            Integer version,
            Decision d,
            Execution execution) {
        boolean clarify = d.http() == 200;
        String status = clarify ? "CLARIFICATION_REQUIRED" : d.http() >= 500 ? "ERROR" : "REJECTED";
        var empty = new QueryResult(List.of(), List.of(), 0, false);
        String message = d.getMessage();
        Score score =
                score(
                        clarify ? 0.3 : 0,
                        Map.of("completeAnswer", 0.0),
                        List.of(d.code()),
                        "No approved result was returned.");
        return new QuestionResponse(
                id,
                status,
                d.http(),
                d.code(),
                message,
                model,
                domain,
                version,
                "[withheld]",
                "",
                new Interpretation(List.of(), List.of(), List.of(), "", List.of()),
                "",
                Map.of(),
                List.of(),
                List.of(),
                List.of(),
                empty,
                new Explanation("", message, List.of()),
                score,
                score,
                List.of(),
                execution,
                null,
                List.of());
    }
}
