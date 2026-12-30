package com.example.texttosql.service.question;

import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.validation.QuestionText;

import java.time.LocalDate;
import java.time.Month;
import java.time.format.TextStyle;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** Check only the change between two independently authorized, complete intents. */
final class FollowUpGuard {
    private static final Pattern MONTH = monthPattern();
    private static final Pattern GROUP =
            Pattern.compile("(?iu)(?<!sort )(?<!order )(?<!rank )\\b(?:by|per|each)\\s+");
    private static final Pattern DAY = Pattern.compile("^[\\s,.-]*\\d");
    private static final Pattern NEGATIVE =
            Pattern.compile("(?iu)\\b(?:not|no|without|except|exclude|excluding)\\s+$");

    private FollowUpGuard() {}

    static void check(QueryIntent previous, QueryPlan plan, String question, LocalDate today) {
        if (previous == null) return;
        var current = plan.intent;
        require(
                previous.table().equals(current.table())
                        && Objects.equals(previous.metric(), current.metric())
                        && previous.operation().equals(current.operation())
                        && Objects.equals(previous.component(), current.component())
                        && previous.fields().equals(current.fields())
                        && Objects.equals(previous.limit(), current.limit())
                        && Objects.equals(previous.sort(), current.sort()));
        // For metrics the catalog already fixes the date column. Details choose it explicitly.
        if (plan.source == null && previous.dateColumn() != null)
            require(previous.dateColumn().equals(current.dateColumn()));
        require(
                current.groupBy().stream()
                                .filter(previous.groupBy()::contains)
                                .toList()
                                .equals(previous.groupBy())
                        && current.joins().containsAll(previous.joins())
                        && current.filters().containsAll(previous.filters())
                        && new HashSet<>(current.filters()).size() == current.filters().size());

        boolean changedPeriod = checkPeriod(previous, current, question, today);
        Set<String> refinements = new HashSet<>();
        for (String field : current.groupBy()) {
            if (previous.groupBy().contains(field)) continue;
            require(namedGrouping(plan, question, field));
            refinements.add(table(field));
        }
        for (var filter : current.filters()) {
            if (previous.filters().contains(filter)) continue;
            // Additional predicates must be literal approved categories, never invented dates,
            // free text or a replacement for a previously selected category.
            require(
                    filter.value() != null
                            && plan.visible(filter.column()).values().contains(filter.value()));
            var mention = words(filter.value()).matcher(QuestionEvidence.categoryText(question));
            require(mention.find());
            boolean excluded = NEGATIVE.matcher(question.substring(0, mention.start())).find();
            require(filter.op().equals(excluded ? "NE" : "EQ"));
            // The new condition may narrow a catalog set but cannot contradict a fixed
            // definition or combine multiple different equalities on one field.
            require(
                    plan.conditions.stream()
                                    .filter(c -> c.column().equals(filter.column()))
                                    .filter(c -> !c.op().equals("IS_NOT_NULL"))
                                    .filter(
                                            c ->
                                                    !(c.op().equals("IN")
                                                            && c.values().contains(filter.value())))
                                    .count()
                            == 1);
            refinements.add(table(filter.column()));
        }
        require(changedPeriod || !refinements.isEmpty());
        checkJoins(previous, plan, refinements);
    }

    private static Pattern monthPattern() {
        var names = new StringJoiner("|", "(?i)\\b(?:", ")\\b");
        for (Month month : Month.values()) {
            names.add(month.getDisplayName(TextStyle.FULL, Locale.ENGLISH));
            names.add(month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH));
        }
        return Pattern.compile(names.toString());
    }

    private static boolean checkPeriod(
            QueryIntent previous, QueryIntent current, String question, LocalDate today) {
        var window = QuestionText.window(question, today);
        var month = MONTH.matcher(question);
        if (window == null && month.find()) {
            // "What about February?" borrows a year only from a single-year interval.
            require(
                    !DAY.matcher(question.substring(month.end())).find()
                            && previous.from() != null
                            && previous.from().getYear()
                                    == previous.until().minusDays(1).getYear());
            String dated =
                    question.substring(0, month.end())
                            + " "
                            + previous.from().getYear()
                            + question.substring(month.end());
            window = QuestionText.window(dated, today);
            require(window != null);
        }
        if (window != null) {
            require(window.from().equals(current.from()) && window.until().equals(current.until()));
        } else {
            require(
                    Objects.equals(previous.from(), current.from())
                            && Objects.equals(previous.until(), current.until()));
        }
        if (!Objects.equals(previous.asOf(), current.asOf())) {
            require(current.asOf() != null && QuestionEvidence.verify(question, current, today));
            return true;
        }
        return !Objects.equals(previous.from(), current.from())
                || !Objects.equals(previous.until(), current.until());
    }

    private static boolean namedGrouping(QueryPlan plan, String question, String field) {
        var cue = GROUP.matcher(question);
        if (!cue.find()) return false;
        String label = question.substring(cue.end());
        if (words(field.substring(field.indexOf('.') + 1)).matcher(label).find()) return true;
        // A physical name may differ from the vocabulary in its catalog description.
        String description = plan.visible(field).description();
        return description != null
                && Arrays.stream(description.split("[^\\p{L}\\p{N}]+"))
                        .anyMatch(
                                token -> token.length() >= 4 && words(token).matcher(label).find());
    }

    // QueryPlan has checked a connected tree of parent joins for aggregates. New branches
    // must end at a named refinement. Never add a child collection to a detail report.
    private static void checkJoins(QueryIntent previous, QueryPlan plan, Set<String> refinements) {
        for (var edge : plan.joins.values()) {
            if (previous.joins().contains(edge.id())) continue;
            require(plan.aggregate);
            require(
                    refinements.contains(edge.toTable())
                            || plan.joins.values().stream()
                                    .anyMatch(other -> edge.toTable().equals(other.fromTable())));
        }
    }

    private static String table(String field) {
        return field.substring(0, field.indexOf('.'));
    }

    private static Pattern words(String phrase) {
        String quoted = Pattern.quote(phrase).replace("_", "\\E[_ ]\\Q");
        return Pattern.compile("(?iu)(?<![\\p{L}\\p{N}_])" + quoted + "(?![\\p{L}\\p{N}_])");
    }

    private static void require(boolean valid) {
        if (!valid)
            throw Decision.clarify(
                    "Please specify a period, grouping or category for the previous"
                            + " report, or start a new question to change the report.");
    }
}
