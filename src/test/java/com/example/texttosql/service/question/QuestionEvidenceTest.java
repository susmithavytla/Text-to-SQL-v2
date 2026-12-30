package com.example.texttosql.service.question;

import static org.junit.jupiter.api.Assertions.*;

import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.validation.QuestionText;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.TextStyle;
import java.util.List;
import java.util.Locale;

class QuestionEvidenceTest {
    private static boolean verify(String text, QueryIntent proposal) {
        return QuestionEvidence.verify(text, proposal, LocalDate.of(2026, 1, 15));
    }

    @Test
    void verifiesCalendarYearsAndRelativeMonthsAgainstThePromptDate() {
        var january = LocalDate.of(2026, 1, 1);
        var previous = request("COUNT", january.minusMonths(1), january);
        assertTrue(verify("How many items last month?", previous));
        assertTrue(verify("Items in the previous month", previous));
        assertTrue(verify("How many items THIS MONTH?", request("COUNT", january, january.plusMonths(1))));
        assertTrue(verify("Count items during 2026", request("COUNT", january, january.plusYears(1))));
        assertThrows(Decision.class, () -> verify("Count items this month", previous));
        assertThrows(Decision.class, () -> verify("Count items for 2026", previous));
        assertNull(QuestionText.window("Items for 2026-01-15", january));
        assertNull(QuestionText.window("Compare this month with last month", january));
        assertNull(QuestionText.window("Items since last month", january));
    }

    private static QueryIntent request(String operation, LocalDate from, LocalDate until) {
        return new QueryIntent(
                "RESOLVED",
                "events",
                operation,
                "items",
                null,
                null,
                null,
                null,
                from,
                until,
                null,
                null,
                null,
                null,
                null,
                null);
    }

    @Test
    void acceptsAllTwelveCalendarMonthsIncludingLeapDaysAndYearRollover() {
        for (int i = 1; i <= 12; i++) {
            var month = YearMonth.of(2024, i);
            String name = month.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH);
            var expected = request("COUNT", month.atDay(1), month.plusMonths(1).atDay(1));
            verify("Count items in " + name + " 2024?", expected);
            assertThrows(
                    Decision.class,
                    () -> verify("Count items in " + name + " 2025?", expected));
        }
    }

    @Test
    void rejectsMissingStaleOrPartialPeriodBeforeSqlGeneration() {
        var first = LocalDate.of(2026, 2, 1);
        for (String operation : List.of("COUNT", "SUM")) {
            for (QueryIntent stale :
                    List.of(
                            request(operation, null, null),
                            request(operation, first.minusMonths(1), first),
                            request(operation, first.plusDays(1), first.plusMonths(1)),
                            request(operation, first, first.plusMonths(1).minusDays(1)))) {
                var stop =
                        assertThrows(
                                Decision.class,
                                () ->
                                        verify(
                                                "Top 2 groups in FEBRUARY 2026, please.", stale));
                assertEquals("INVALID_INTENT", stop.code());
            }
        }
    }

    @Test
    void leavesComplexPeriodsToTheNormalChecks() {
        for (String expression :
                List.of(
                        "January and February 2026",
                        "January 2026 to April 2026",
                        "after January 2026",
                        "since January 2026",
                        "January 2026 onwards",
                        "on 15 January 2026",
                        "the first week of January 2026",
                        "January 2026 compared with 2025",
                        "January 2026 vs last year",
                        "January 2026 and 2026-04-01",
                        "next month",
                        "January 2026 as of yesterday")) {
            assertDoesNotThrow(
                    () ->
                            verify(
                                    "Count items " + expression, request("COUNT", null, null)),
                    expression);
        }
    }

    @Test
    void verifiesPeriodsForDetailsAndCalculationsAndRejectsMissingTopN() {
        for (String operation : List.of("DETAIL", "CALCULATE")) {
            assertThrows(Decision.class,
                    () -> verify("January 2026", request(operation, null, null)));
        }
        assertThrows(Decision.class,
                () -> verify("Top 2 groups", request("SUM", null, null)));
        assertThrows(Decision.class,
                () -> verify("As of 2026-01-31", request("CALCULATE", null, null)));
    }

    @Test
    void keepsDatesSignsComparatorsNegationAndQuantitiesInOrder() {
        assertEquals(
                List.of(
                        "top",
                        "3",
                        "not",
                        "<=",
                        "-2.5",
                        "%",
                        "after",
                        "2025-04-03",
                        "before",
                        "may",
                        "2026"),
                QuestionText.literals(
                        "Top 3 items NOT <= -2.5% after 2025-04-03 but before May 2026"));
        var initial = QuestionText.literals("How many items in February 2026?");
        assertEquals(
                initial,
                QuestionText.literals(
                        "Give me the total number of entries during FEBRUARY 2026."));
        for (String change :
                List.of(
                        "excluding",
                        "before",
                        "after",
                        "without",
                        "above",
                        "lowest",
                        "except",
                        "distinct",
                        "yesterday",
                        "not",
                        "never",
                        "last",
                        "next",
                        "top 2")) {
            assertNotEquals(
                    initial,
                    QuestionText.literals(change + " items in February 2026?"),
                    change);
        }
    }

    @Test
    void equivalentShortMonthsMustStillResolveToTheRightCalendarInterval() {
        var start = LocalDate.of(2026, 1, 1);
        var intent = request("COUNT", start, start.plusMonths(1));
        assertDoesNotThrow(
                () -> verify("Tally observations for Jan 2026", intent));
        assertThrows(
                Decision.class,
                () -> verify("Tally observations for Feb 2026", intent));
    }
}
