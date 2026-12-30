package com.example.texttosql.service.question;

import static org.junit.jupiter.api.Assertions.*;

import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDate;

class FollowUpGuardTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final LocalDate TODAY = LocalDate.of(2030, 4, 23);
    private static final String JAN = ",\"from\":\"2026-01-01\",\"until\":\"2026-02-01\"";
    private static final String FEB = ",\"from\":\"2026-02-01\",\"until\":\"2026-03-01\"";
    private static final String LOANS =
            "\"operation\":\"COUNT\",\"table\":\"loans\",\"metric\":\"issued_loans\"";
    private static final String BOOKS =
            "\"operation\":\"COUNT\",\"table\":\"checkouts\",\"metric\":\"open_checkouts\"";
    private static final String CHANNEL = ",\"groupBy\":[\"checkouts.channel\"]";
    private static final String GENRE = ",\"groupBy\":[\"books.genre\"]";
    private static final String JOIN = ",\"joins\":[\"checkouts_to_books\"]";
    private static final String KIOSK =
            ",\"filters\":[{\"column\":\"checkouts.channel\",\"op\":\"EQ\",\"value\":\"KIOSK\"}]";

    private record Context(DomainCatalog catalog, UserScope scope) {
        QueryPlan plan(String body) {
            var intent =
                    JSON.readValue("{\"status\":\"RESOLVED\"," + body + "}", QueryIntent.class);
            return QueryPlan.validate(catalog, scope, intent);
        }

        void accept(String before, String question, String after) {
            var updated = plan(after);
            QuestionEvidence.assess(question, updated, TODAY);
            FollowUpGuard.check(plan(before).intent, updated, question, TODAY);
        }

        void missingCategory(String question, String body) {
            var proposed = plan(body);
            var stop = assertThrows(Decision.class,
                    () -> QuestionEvidence.assess(question, proposed, TODAY), question);
            assertEquals("CLARIFICATION_REQUIRED", stop.code());
        }

        void clarify(String before, String question, String after) {
            var prior = plan(before).intent;
            var updated = plan(after);
            var stop =
                    assertThrows(
                            Decision.class,
                            () -> FollowUpGuard.check(prior, updated, question, TODAY),
                            question + " " + after);
            assertEquals("CLARIFICATION_REQUIRED", stop.code());
        }
    }

    private Context context(String domain, String role) throws Exception {
        try (var in =
                new ClassPathResource("static/samples/" + domain + "-v1.json").getInputStream()) {
            return new Context(
                    JSON.readValue(in, DomainCatalog.class),
                    new UserScope("demo", role, 1, null, 10L, domain));
        }
    }

    @Test
    void resolvesABareMonthInThePriorReportsYearAndRetainsTheNewPeriodWhenGrouping()
            throws Exception {
        var bank = context("banking", "EMPLOYEE");
        bank.accept(LOANS + JAN, "What about February?", LOANS + FEB);
        bank.accept(LOANS + JAN, "And Feb?", LOANS + FEB);
        bank.accept(
                LOANS + FEB,
                "Break that down by loan type.",
                LOANS + FEB + ",\"groupBy\":[\"loans.kind\"]");
        bank.accept(LOANS + JAN, "How about February 2031?", LOANS + FEB.replace("2026", "2031"));
        bank.accept(
                LOANS + JAN,
                "What about last month?",
                LOANS + ",\"from\":\"2030-03-01\",\"until\":\"2030-04-01\"");
        bank.clarify(LOANS + JAN, "What about February?", LOANS + FEB.replace("2026", "2030"));
        bank.clarify(LOANS + JAN, "What about February?", LOANS + JAN);
        bank.clarify(LOANS + JAN, "What about February?", LOANS + FEB.replace("03-01", "02-28"));
        bank.clarify(LOANS, "What about February?", LOANS + FEB);
        bank.clarify(LOANS + JAN, "January or February?", LOANS + FEB);
        bank.clarify(LOANS + JAN, "How about February 15?", LOANS + FEB);
        bank.clarify(LOANS + JAN.replace("2026-01", "2025-01"), "How about February?", LOANS + FEB);
    }

    @Test
    void rejectsChangesOfSubjectAndHallucinatedGroupingOrRanking() throws Exception {
        var bank = context("banking", "EMPLOYEE");
        String deposits =
                "\"operation\":\"COUNT\",\"table\":\"deposits\",\"metric\":\"posted_inflows\"";
        bank.clarify(LOANS + JAN, "What about February?", deposits + FEB);
        bank.clarify(
                deposits + JAN, "What about February?", deposits.replace("COUNT", "SUM") + FEB);
        var library = context("library", "LIBRARIAN");
        library.clarify(
                BOOKS + JAN,
                "What about February?",
                BOOKS.replace("open_checkouts", "completed_returns") + FEB);
        library.clarify(BOOKS + JAN, "What about February?", BOOKS + CHANNEL + FEB);
        library.clarify(BOOKS + JAN + CHANNEL, "What about February?", BOOKS + FEB);
        library.clarify(BOOKS + JAN, "Break that down by channel.", BOOKS + CHANNEL);
        library.clarify(BOOKS + JAN, "Break that down by channel.", BOOKS + CHANNEL + FEB);
        library.clarify(BOOKS + JAN, "What else?", BOOKS + JAN);
        String ranked = CHANNEL + ",\"limit\":3,\"sort\":\"DESC\"";
        library.clarify(BOOKS + JAN + ranked, "What about February?", BOOKS + FEB + CHANNEL);
        library.clarify(BOOKS + JAN + CHANNEL, "What about February?", BOOKS + FEB + ranked);
    }

    @Test
    void requiresExplicitFiltersAndPreservesEveryPriorConstraint() throws Exception {
        var library = context("library", "LIBRARIAN");
        library.accept(BOOKS + JAN, "Only kiosk.", BOOKS + JAN + KIOSK);
        library.accept(BOOKS + JAN + KIOSK, "What about February?", BOOKS + FEB + KIOSK);
        library.clarify(BOOKS + JAN + KIOSK, "What about February?", BOOKS + FEB);
        library.clarify(
                BOOKS + JAN + KIOSK,
                "What about February?",
                BOOKS + FEB + KIOSK.replace("KIOSK", "DESK"));
        library.clarify(BOOKS + JAN, "What about February?", BOOKS + FEB + KIOSK);
        library.clarify(BOOKS + JAN, "Only kiosk.", BOOKS + JAN + KIOSK.replace("EQ", "NE"));
        library.clarify(
                BOOKS + JAN,
                "Only returned.",
                BOOKS + JAN + KIOSK.replace("channel", "status").replace("KIOSK", "RETURNED"));
        library.clarify(
                BOOKS + JAN,
                "Either kiosk or desk.",
                BOOKS
                        + JAN
                        + KIOSK.substring(0, KIOSK.length() - 1)
                        + ",{\"column\":\"checkouts.channel\",\"op\":\"EQ\",\"value\":\"DESK\"}]");
    }

    @Test
    void permitsOnlyJoinsRequiredForAnExplicitRefinement() throws Exception {
        var library = context("library", "LIBRARIAN");
        library.accept(BOOKS + JAN, "Break that down by channel.", BOOKS + JAN + CHANNEL);
        library.accept(BOOKS + JAN, "Break that down by genre.", BOOKS + JAN + JOIN + GENRE);
        library.clarify(BOOKS + JAN, "Break that down by genre.", BOOKS + JAN + CHANNEL);
        library.clarify(BOOKS + JAN, "Sort by channel.", BOOKS + JAN + CHANNEL);
        library.clarify(BOOKS + JAN, "Break that down by channel.", BOOKS + JAN + CHANNEL + JOIN);
        library.clarify(BOOKS + JAN + JOIN + GENRE, "What about February?", BOOKS + FEB);
    }

    @Test
    void initialAggregateRequiresTheNamedParentCategoryInBothDomains() throws Exception {
        var bank = context("banking", "EMPLOYEE");
        String sum = "\"operation\":\"SUM\",\"table\":\"deposits\",\"metric\":\"posted_inflows\"";
        String join = ",\"joins\":[\"deposits_to_accounts\"]";
        String savings =
                ",\"filters\":[{\"column\":\"accounts.kind\",\"op\":\"EQ\",\"value\":\"SAVINGS\"}]";
        String question = "What was the total deposit amount for savings accounts in January 2026?";
        bank.missingCategory(question, sum + JAN);
        bank.missingCategory(question, sum + JAN + join);
        QuestionEvidence.assess(question, bank.plan(sum + JAN + join + savings), TODAY);

        var library = context("library", "LIBRARIAN");
        String books = "How many open checkouts of science books in January 2026?";
        String science =
                ",\"filters\":[{\"column\":\"books.genre\",\"op\":\"EQ\",\"value\":\"SCIENCE\"}]";
        library.missingCategory(books, BOOKS + JAN);
        QuestionEvidence.assess(books, library.plan(BOOKS + JAN + JOIN + science), TODAY);
    }

    @Test
    void calendarWordingDoesNotSupplyAParentCategory() throws Exception {
        var bank = context("banking", "EMPLOYEE");
        String sum = "\"operation\":\"SUM\",\"table\":\"deposits\",\"metric\":\"posted_inflows\"";
        String period = ",\"from\":\"2030-04-01\",\"until\":\"2030-05-01\"";
        String current =
                ",\"joins\":[\"deposits_to_accounts\"],\"filters\":["
                        + "{\"column\":\"accounts.kind\",\"op\":\"EQ\",\"value\":\"CURRENT\"}]";
        String all = "What was the total deposit amount for the current month?";
        String scoped = "What was the total deposit amount for the current month in current accounts?";
        QuestionEvidence.assess(all, bank.plan(sum + period), TODAY);
        bank.missingCategory(scoped, sum + period);
        QuestionEvidence.assess(scoped, bank.plan(sum + period + current), TODAY);
        bank.accept(sum + JAN, "What about the current month?", sum + period);
        bank.clarify(sum + JAN, "What about the current month?", sum + period + current);
    }

    @Test
    void periodChangeCannotHideAnOmittedJoinedCategory() throws Exception {
        var bank = context("banking", "EMPLOYEE");
        String sum = "\"operation\":\"SUM\",\"table\":\"deposits\",\"metric\":\"posted_inflows\"";
        String savings =
                ",\"joins\":[\"deposits_to_accounts\"],\"filters\":["
                        + "{\"column\":\"accounts.kind\",\"op\":\"EQ\",\"value\":\"SAVINGS\"}]";
        String request = "What about February, only savings accounts?";
        var stop = assertThrows(Decision.class, () -> bank.accept(sum + JAN, request, sum + FEB));
        assertEquals("CLARIFICATION_REQUIRED", stop.code());
        bank.accept(sum + JAN, request, sum + FEB + savings);
        bank.clarify(sum + JAN + savings, "What about February?", sum + FEB);
        bank.accept(sum + JAN + savings, "What about February?", sum + FEB + savings);
    }

    @Test
    void preservesDetailFieldsNullChecksAndAsOfDates() throws Exception {
        var bank = context("banking", "CUSTOMER");
        String detail =
                "\"operation\":\"DETAIL\",\"table\":\"loans\",\"fields\":[\"loans.kind\",\"loans.principal\"]";
        String issued = ",\"filters\":[{\"column\":\"loans.disbursed_on\",\"op\":\"IS_NOT_NULL\"}";
        String card = "{\"column\":\"loans.kind\",\"op\":\"EQ\",\"value\":\"CARD\"}";
        String prior = detail + issued + "]";
        String narrowed = detail + issued + "," + card + "]";
        bank.accept(prior, "Only credit card loans.", narrowed);
        bank.clarify(prior, "Only credit card loans.", detail + ",\"filters\":[" + card + "]");
        bank.clarify(
                prior, "Only credit card loans.", narrowed.replace("principal", "disbursed_on"));
        String asOf =
                """
"operation":"CALCULATE","table":"installments","metric":"overdue","asOf":"2026-01-31",
"fields":["installments.due_on"],"joins":["emi_payments_to_installments"]
""";
        String changed = asOf.replace("01-31", "02-28");
        bank.accept(asOf, "And as of 2026-02-28?", changed);
        bank.accept(asOf, "And as-of 2026-02-28?", changed);
        bank.clarify(asOf, "What about those?", changed);
        bank.clarify(asOf, "What about February?", changed);
    }
}
