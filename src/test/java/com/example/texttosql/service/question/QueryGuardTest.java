package com.example.texttosql.service.question;

import static org.junit.jupiter.api.Assertions.*;

import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.dto.ai.SqlCandidate;
import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;

import tools.jackson.databind.json.JsonMapper;

import java.util.*;

class QueryGuardTest {
    final JsonMapper json = JsonMapper.builder().build();
    final SqlGuard guard = new SqlGuard();
    final UserScope scope = new UserScope("operator", "LIBRARIAN", 9, null, 31L, "library");
    final String intent =
            """
            {"status":"RESOLVED","table":"checkouts","metric":"open_checkouts","operation":"COUNT",
             "groupBy":["books.genre"],"joins":["checkouts_to_books"]}
            """;
    final String sql =
            "SELECT b.genre, COUNT(*) AS n FROM library.checkouts c JOIN library.books b ON"
                + " c.network_id=b.network_id AND c.site_id=b.site_id AND c.book_no=b.book_no WHERE"
                + " c.status=:state GROUP BY b.genre";
    final List<SqlCandidate.Binding> bindings =
            List.of(new SqlCandidate.Binding("state", "TEXT", "OPEN"));
    DomainCatalog catalog;
    QueryPlan plan;

    @BeforeEach
    void prepare() throws Exception {
        try (var in = new ClassPathResource("static/samples/library-v1.json").getInputStream()) {
            catalog = json.readValue(in, DomainCatalog.class);
        }
        plan = validate(intent);
    }

    QueryPlan validate(String raw) {
        return QueryPlan.validate(catalog, scope, json.readValue(raw, QueryIntent.class));
    }

    @Test
    void acceptsDifferentAliasAndJoinKeyOrderButOnlyTheDeclaredValues() {
        String alternate =
                sql.replace("b.", "bk.")
                        .replace("books b ", "books AS bk ")
                        .replace(" AS n ", " AS count_per_group ")
                        .replace("c.network_id=bk.network_id", "bk.network_id=c.network_id");
        assertEquals(
                Map.of("state", "OPEN"),
                guard.check(new SqlCandidate(alternate, bindings), plan).parameters());
        for (String value : List.of("RETURNED", "unknown", "OPEN OR TRUE")) {
            assertThrows(
                    Decision.class,
                    () ->
                            guard.check(
                                    new SqlCandidate(
                                            sql,
                                            List.of(
                                                    new SqlCandidate.Binding(
                                                            "state", "TEXT", value))),
                                    plan));
        }
        assertThrows(Decision.class, () -> guard.check(new SqlCandidate(sql, List.of()), plan));
        assertThrows(
                Decision.class,
                () ->
                        guard.check(
                                new SqlCandidate(sql, List.of(bindings.get(0), bindings.get(0))),
                                plan));
    }

    @Test
    void checksRlsOnEveryTableRequiredForTheSignedInRolesScope() throws Exception {
        try (var in = new ClassPathResource("static/samples/banking-v1.json").getInputStream()) {
            var bank = json.readValue(in, DomainCatalog.class);
            var intent =
                    json.readValue(
                            """
{"status":"RESOLVED","table":"deposits","metric":"posted_inflows","operation":"COUNT"}
""",
                            QueryIntent.class);
            var draft =
                    new SqlCandidate(
                            "SELECT COUNT(*) AS n FROM banking.deposits d WHERE d.status = :state",
                            List.of(new SqlCandidate.Binding("state", "TEXT", "POSTED")));
            var customer = new UserScope("c", "CUSTOMER", 1, 101L, null, "banking");
            var employee = new UserScope("e", "EMPLOYEE", 1, null, 10L, "banking");
            assertEquals(
                    Set.of("banking.deposits", "banking.accounts", "banking.account_holders"),
                    Set.copyOf(
                            guard.check(draft, QueryPlan.validate(bank, customer, intent))
                                    .relations()));
            assertEquals(
                    Set.of("banking.deposits", "banking.accounts"),
                    Set.copyOf(
                            guard.check(draft, QueryPlan.validate(bank, employee, intent))
                                    .relations()));
        }
    }

    @Test
    void allRecordedQueriesConformToPublishedPolicies() throws Exception {
        var recordings = json.readTree(new ClassPathResource("reference-queries.json").getInputStream());
        int checked = 0;
        for (var row : recordings) {
            if (!row.hasNonNull("draft")) continue;
            String path = "static/samples/" + row.get("sample").asString() + ".json";
            try (var in = new ClassPathResource(path).getInputStream()) {
                var active = json.readValue(in, DomainCatalog.class);
                var user =
                        new UserScope(
                                "actor",
                                row.get("role").asString(),
                                1,
                                null,
                                10L,
                                active.domain().id());
                assertDoesNotThrow(
                        () -> {
                            var valid =
                                    QueryPlan.validate(
                                            active,
                                            user,
                                            json.treeToValue(row.get("intent"), QueryIntent.class));
                            if (row.hasNonNull("previousIntent")) {
                                var previous =
                                        json.treeToValue(
                                                row.get("previousIntent"), QueryIntent.class);
                                QueryPlan.validate(active, user, previous);
                                var text = row.get("question").asString();
                                var today = java.time.LocalDate.of(2030, 10, 1);
                                QuestionEvidence.assess(text, valid, today);
                                FollowUpGuard.check(previous, valid, text, today);
                            }
                            var built = JooqReportBuilder.build(valid);
                            assertEquals(built, JooqReportBuilder.build(valid));
                            assertDoesNotThrow(() -> guard.check(built, valid), built.sql());
                            guard.check(
                                    json.treeToValue(row.get("draft"), SqlCandidate.class), valid);
                        },
                        row.get("question").asString());
                checked++;
            }
        }
        assertTrue(checked >= 43);
    }

    @Test
    void computedReportsMustPreserveTheFormulaAndAllRequiredOperands() throws Exception {
        try (var in = new ClassPathResource("reference-queries.json").getInputStream();
                var bank =
                        new ClassPathResource("static/samples/banking-v1.json").getInputStream()) {
            var active = json.readValue(bank, DomainCatalog.class);
            int checked = 0;
            for (var row : json.readTree(in)) {
                if (!"banking-v1".equals(row.path("sample").asString())
                        || !"CALCULATE".equals(row.at("/intent/operation").asString(""))) continue;
                var scope =
                        new UserScope("actor", row.get("role").asString(), 1, null, 10L, "banking");
                var intent = json.treeToValue(row.get("intent"), QueryIntent.class);
                var plan = QueryPlan.validate(active, scope, intent);
                var draft = json.treeToValue(row.get("draft"), SqlCandidate.class);
                guard.check(draft, plan);
                if (plan.temporal) {
                    rejectChange(plan, draft, "i.amount_due - ", "i.amount_due + ");
                    rejectChange(plan, draft, "SUM(p.amount), 0", "SUM(p.amount), 1");
                    rejectChange(
                            plan,
                            draft,
                            "LEFT JOIN banking.emi_payments",
                            "JOIN banking.emi_payments");
                    var split =
                            json.writeValueAsString(intent)
                                    .replace("installments.emi_no", "emi_payments.amount");
                    assertThrows(
                            Decision.class,
                            () ->
                                    QueryPlan.validate(
                                            active,
                                            scope,
                                            json.readValue(split, QueryIntent.class)));
                } else {
                    rejectChange(plan, draft, "100.0 *", "1 *");
                    rejectChange(plan, draft, " >= t.target", " < t.target");
                    rejectChange(plan, draft, " / t.target", " * t.target");
                    rejectChange(plan, draft, "t.target > 0", "t.target >= 0");
                    rejectChange(
                            plan,
                            draft,
                            "LEFT JOIN banking.monthly_targets",
                            "JOIN banking.monthly_targets");
                    if ("COUNT_OR_SUM".equals(plan.source.aggregation()))
                        rejectChange(
                                plan, draft, "COALESCE(SUM(x.amount), 0)", "COUNT(x.posted_on)");
                }
                checked++;
            }
            assertTrue(checked >= 3);
        }
    }

    private void rejectChange(QueryPlan plan, SqlCandidate original, String before, String after) {
        String modified = original.sql().replace(before, after);
        assertNotEquals(original.sql(), modified);
        var changed = new SqlCandidate(modified, original.parameters());
        assertThrows(Decision.class, () -> guard.check(changed, plan), after);
    }

    @Test
    void asOfBalanceRequiresTheEntireEligibleEventHistory() throws Exception {
        try (var in = new ClassPathResource("static/samples/banking-v1.json").getInputStream()) {
            var bank = json.readValue(in, DomainCatalog.class);
            var customer = new UserScope("holder", "CUSTOMER", 1, 101L, null, "banking");
            String request =
                    """
                    {"status":"RESOLVED","operation":"CALCULATE","table":"installments",
                     "metric":"overdue","asOf":"2026-01-31","fields":["installments.emi_no"],
                     "joins":["installments_to_loans","emi_payments_to_installments"],
                     "filters":[%s]}
                    """;
            var homeOnly =
                    request.formatted(
                            """
                            {"column":"loans.kind","op":"EQ","value":"HOME"}
                            """);
            assertDoesNotThrow(
                    () ->
                            QueryPlan.validate(
                                    bank, customer, json.readValue(homeOnly, QueryIntent.class)));

            // A single-day window would hide the Jan 14 payment and inflate the Jan 31 balance.
            for (String filter :
                    List.of(
                            """
                            {"column":"emi_payments.posted_on","op":"GTE","value":"2026-01-31"}
                            """,
                            """
                            {"column":"emi_payments.status","op":"EQ","value":"REVERSED"}
                            """)) {
                var altered = json.readValue(request.formatted(filter), QueryIntent.class);
                var stop =
                        assertThrows(
                                Decision.class, () -> QueryPlan.validate(bank, customer, altered));
                assertEquals("INVALID_INTENT", stop.code());
            }
        }
    }

    @Test
    void derivedMetricRejectsUnrelatedManySideThatWouldMultiplyTheNumerator() throws Exception {
        try (var in = new ClassPathResource("static/samples/banking-v1.json").getInputStream()) {
            var bank = json.readValue(in, DomainCatalog.class);
            var employee = new UserScope("actor", "EMPLOYEE", 1, null, 10L, "banking");
            var fanout =
                    json.readValue(
                            """
{"status":"RESOLVED","operation":"CALCULATE","table":"monthly_targets",
 "metric":"target_rate","component":"LOAN_COUNT","fields":["monthly_targets.target"],
 "joins":["loans_to_branches","monthly_targets_to_branches","accounts_to_branches"],
 "from":"2026-01-01","until":"2026-02-01"}
""",
                            QueryIntent.class);
            assertThrows(Decision.class, () -> QueryPlan.validate(bank, employee, fanout));
        }
    }

    @Test
    void topNRequiresAnExplicitRankingAndDeterministicTieBreak() {
        String ranked =
                intent.replace(
                        "\"operation\":\"COUNT\"",
                        "\"operation\":\"COUNT\",\"sort\":\"DESC\",\"limit\":2");
        var rankedPlan = validate(ranked);
        var params = List.of(bindings.get(0), new SqlCandidate.Binding("max", "INTEGER", "2"));
        String order = sql + " ORDER BY n DESC, b.genre ASC LIMIT :max";
        guard.check(new SqlCandidate(order, params), rankedPlan);
        rejectChange(rankedPlan, new SqlCandidate(order, params), ", b.genre ASC", "");
        assertThrows(Decision.class, () -> validate(ranked.replace("\"sort\":\"DESC\",", "")));
    }

    @Test
    void anOuterJoinCannotTurnARequiredFilterIntoAnOptionalMatch() throws Exception {
        try (var in = new ClassPathResource("static/samples/banking-v1.json").getInputStream()) {
            var bank = json.readValue(in, DomainCatalog.class);
            var user = new UserScope("holder", "CUSTOMER", 1, 101L, null, "banking");
            var request =
                    json.readValue(
                            """
{"status":"RESOLVED","operation":"DETAIL","table":"accounts",
 "fields":["accounts.balance"],"joins":["account_holders_to_accounts"],
 "filters":[{"column":"account_holders.role","op":"NE","value":"SOLE"}]}
""",
                            QueryIntent.class);
            var plan = QueryPlan.validate(bank, user, request);
            var draft =
                    new SqlCandidate(
                            "SELECT a.balance FROM banking.accounts a JOIN banking.account_holders"
                                + " h ON a.bank_id=h.bank_id AND a.account_id=h.account_id AND"
                                + " h.role<>:role",
                            List.of(new SqlCandidate.Binding("role", "TEXT", "SOLE")));
            guard.check(draft, plan);
            rejectChange(plan, draft, " JOIN ", " LEFT JOIN ");
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "books.book_no",
                "checkouts.site_id",
                "books.shelf_code",
                "checkouts.status",
                "customers.name"
            })
    void rejectsSensitiveUnknownAndNonGroupableFieldsBeforeDrafting(String field) {
        assertThrows(Decision.class, () -> validate(intent.replace("books.genre", field)));
    }

    @Test
    void rejectsUnknownRolesDetailsAndUnsupportedMetrics() {
        assertThrows(Decision.class, () -> validate(intent.replace("open_checkouts", "other")));
        assertThrows(Decision.class, () -> validate(intent.replace("COUNT", "DETAIL")));
        assertThrows(Decision.class, () -> validate(intent.replace("checkouts_to_books", "bogus")));
    }

    @Test
    void refusesUnsafeSqlAndHiddenChannels() {
        for (String bad :
                List.of(
                        "DELETE FROM library.books",
                        "SELECT * FROM library.books",
                        sql + "; SELECT 1",
                        sql + " FOR UPDATE",
                        sql + " -- comment",
                        sql + " UNION SELECT 0,1",
                        "WITH s AS (SELECT 1) " + sql,
                        sql + " ORDER BY b.book_no",
                        sql + " OFFSET 1",
                        sql.replace("c.site_id=b.site_id AND ", ""),
                        sql.replace(" JOIN ", " CROSS JOIN "),
                        sql.replace("FROM library.", "FROM other."),
                        sql.replace("b.genre", "b.book_no"),
                        sql.replace("COUNT(*)", "COUNT(b.book_no)"),
                        sql.replace("COUNT(*)", "pg_sleep(1)"),
                        sql.replace("COUNT(*)", "(SELECT COUNT(*) FROM library.books)"),
                        sql.replace("c.status=:state", "c.status=:state OR TRUE"),
                        sql.replace("c.status=:state", "c.status<>:state"),
                        sql.replace("c.status=:state", "c.status=:state AND c.site_id=:state"),
                        sql.replace("WHERE c.status=:state ", ""),
                        sql + " HAVING COUNT(*)>2")) {
            assertThrows(
                    Decision.class, () -> guard.check(new SqlCandidate(bad, bindings), plan), bad);
        }
    }
}
