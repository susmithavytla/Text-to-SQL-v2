package com.example.texttosql.service.question;

import static org.junit.jupiter.api.Assertions.*;

import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "QUERY_DB_PASSWORD", matches = ".+")
class SafeQueryExecutorTest {
    private final String url = System.getenv("TEST_DB_URL");
    private final String password = System.getenv("QUERY_DB_PASSWORD");
    private final SafeQueryExecutor executor = new SafeQueryExecutor(url, password);
    private final UserScope customer =
            new UserScope("customer", "CUSTOMER", 1, 101L, null, "banking");
    private final UserScope coHolder =
            new UserScope("customer2", "CUSTOMER", 1, 102L, null, "banking");
    private final UserScope employee =
            new UserScope("employee", "EMPLOYEE", 1, null, 10L, "banking");
    private final UserScope traveler =
            new UserScope("traveler", "TRAVELER", 7, 11L, null, "travel");

    @Test
    void aTableWithoutActiveRowSecurityCannotBeUsedForAnAnswer() {
        var query = new ApprovedQuery("SELECT 1", Map.of(), List.of("pg_catalog.pg_class"));
        assertThrows(Decision.class, () -> executor.execute(query, employee, 1));
    }

    @Test
    void databaseDeniesBusinessRowsWithoutScopeAndForbidsRegistryAndLoginData() {
        var raw = new JdbcTemplate(new DriverManagerDataSource(url, "question_reader", password));
        assertEquals(0L, raw.queryForObject("SELECT count(*) FROM banking.loans", Long.class));
        assertEquals(0L, raw.queryForObject("SELECT count(*) FROM travel.bookings", Long.class));
        assertThrows(
                DataAccessException.class,
                () -> raw.queryForList("SELECT * FROM platform.active_domains"));
        assertThrows(
                DataAccessException.class,
                () -> raw.queryForList("SELECT * FROM bank_auth.app_users"));
        assertThrows(
                DataAccessException.class,
                () -> raw.queryForList("SELECT last4 FROM banking.cards"));
        assertFalse(
                raw.queryForObject(
                        "SELECT has_table_privilege(current_user, 'banking.loans', 'UPDATE')",
                        Boolean.class));
    }

    @Test
    void usesDedicatedReadOnlyTransactionWithServerTimeoutAndBoundValues() {
        var q =
                new ApprovedQuery(
                        """
SELECT current_user, current_setting('transaction_read_only'),
       current_setting('statement_timeout'), :label AS label, CAST(:date AS date) AS day
""",
                        Map.of("label", "O'Brien", "date", LocalDate.of(2026, 1, 31)));
        var result = executor.execute(q, customer, 5);
        assertEquals(
                List.of("question_reader", "on", "2s", "O'Brien", LocalDate.of(2026, 1, 31)),
                result.rows().get(0));
    }

    @Test
    void jointHoldersSeeSharedDepositsAndOnlyTheirOwnLoans() {
        String deposits =
                "SELECT sum(amount) FROM banking.deposits WHERE status='POSTED' AND posted_on"
                        + " BETWEEN DATE '2026-01-01' AND DATE '2026-01-31'";
        assertEquals(new BigDecimal("15000.00"), scalar(deposits, customer));
        assertEquals(new BigDecimal("20000.00"), scalar(deposits, coHolder));
        assertEquals(new BigDecimal("20000.00"), scalar(deposits, employee));
        String jan =
                "SELECT count(*) FROM banking.loans WHERE disbursed_on BETWEEN DATE '2026-01-01'"
                        + " AND DATE '2026-01-31'";
        assertEquals(3L, scalar(jan, customer));
        assertEquals(2L, scalar(jan, coHolder));
        assertEquals(4L, scalar(jan, employee));
        assertEquals(
                1L, scalar(jan, new UserScope("employee2", "EMPLOYEE", 1, null, 20L, "banking")));
        assertEquals(0L, scalar("SELECT count(*) FROM banking.monthly_targets", customer));
        assertEquals(0L, scalar("SELECT count(*) FROM banking.cards", employee));
        assertEquals(0L, scalar("SELECT count(*) FROM banking.installments", employee));
        assertEquals(0L, scalar("SELECT count(*) FROM banking.emi_payments", employee));
        assertEquals(0L, scalar("SELECT count(*) FROM banking.account_holders", employee));
    }

    @Test
    void roleAndTenantApplyEvenWhenSqlHasNoPredicates() {
        String bookings = "SELECT count(*) FROM travel.bookings";
        assertEquals(4L, scalar(bookings, traveler));
        assertEquals(0L, scalar(bookings, customer));
        assertEquals(0L, scalar("SELECT count(*) FROM banking.loans", traveler));
        assertEquals(0L, scalar("SELECT count(*) FROM banking.loans WHERE bank_id <> 1", employee));
        assertEquals(
                0L,
                scalar("SELECT count(*) FROM banking.loans WHERE borrower_id <> 101", customer));
        assertEquals(
                0L, scalar("SELECT count(*) FROM banking.deposits WHERE bank_id <> 1", customer));
    }

    @Test
    void sameCustomerAndLoanNumbersResolveToDifferentRowsInDifferentBanks() {
        var otherBank = new UserScope("other", "CUSTOMER", 2, 101L, null, "banking");
        String principal = "SELECT sum(principal) FROM banking.loans WHERE loan_id = 5001";
        assertEquals(new BigDecimal("500000.00"), scalar(principal, customer));
        assertEquals(new BigDecimal("9000000.00"), scalar(principal, otherBank));
        assertNull(scalar(principal, coHolder));
        assertThrows(
                DataAccessException.class,
                () -> scalar("SELECT name FROM banking.customers", customer));
    }

    @Test
    void reviewedReferenceSqlMatchesGoldenRowsUnderEachLoginScope() throws Exception {
        var json = JsonMapper.builder().build();
        var users = new HashMap<String, UserScope>();
        var identities = Files.readString(Path.of("config/demo-users.json"));
        for (var user : json.readValue(identities, UserScope[].class))
            users.put(user.username(), user);

        int checked = 0;
        for (var example : json.readTree(Files.readString(Path.of("docs/golden.json")))) {
            String id = example.get("id").asString();
            if (!example.get("expectedExecution").asBoolean()) {
                assertFalse(example.has("referenceSql"), id);
                continue;
            }
            var user = users.get(example.get("user").asString());
            assertNotNull(user, id);
            assertEquals(example.get("domain").asString(), user.domainId(), id);
            // Only checked-in reference queries use this test path. API drafts pass SqlGuard.
            var query = new ApprovedQuery(example.get("referenceSql").asString(), Map.of());
            var result = executor.execute(query, user, 200);
            assertFalse(result.truncated(), id);
            var rows = new StringJoiner(";");
            for (var row : result.rows()) {
                var cells = new StringJoiner("|");
                for (var cell : row)
                    cells.add(
                            cell instanceof BigDecimal number
                                    ? number.stripTrailingZeros().toPlainString()
                                    : String.valueOf(cell));
                rows.add(cells.toString());
            }
            assertEquals(example.get("expectedRows").asString(), rows.toString(), id);
            checked++;
        }
        assertTrue(checked >= 8, "Keep at least eight executable reference questions");
    }

    @Test
    void enforcesBothCatalogAndAbsoluteLimitsWithoutDroppingNulls() {
        var q =
                new ApprovedQuery(
                        "SELECT n, CAST(NULL AS text) AS note FROM generate_series(1, 201) AS n",
                        Map.of());
        var result = executor.execute(q, customer, 3);
        assertEquals(List.of("n", "note"), result.columns());
        assertEquals(3, result.rowCount());
        assertEquals(3, result.rows().size());
        assertNull(result.rows().get(0).get(1));
        assertTrue(result.truncated());
        assertEquals(200, executor.execute(q, customer, 1000).rowCount());
        var exact = executor.execute(new ApprovedQuery("SELECT 1 AS n", Map.of()), customer, 1);
        assertFalse(exact.truncated());
        assertThrows(IllegalArgumentException.class, () -> executor.execute(q, customer, 0));
    }

    @Test
    void missingAndMixedIdentityClaimsNeverReachBusinessSql() {
        var missing = new UserScope("missing", "CUSTOMER", 1, null, null, "banking");
        var mixed = new UserScope("mixed", "CUSTOMER", 1, 101L, 10L, "banking");
        assertThrows(
                IllegalArgumentException.class,
                () -> scalar("SELECT count(*) FROM banking.loans", missing));
        assertThrows(
                IllegalArgumentException.class,
                () -> scalar("SELECT count(*) FROM banking.loans", mixed));
    }

    @Test
    void plannerRejectsExpensiveScanBeforeTheAnswerStatementAndReleasesTheConnection() {
        var constrained = new SafeQueryExecutor(url, password, new QueryCostGuard(1, 1000000, 128, 24, 32));
        var read = new java.util.concurrent.atomic.AtomicBoolean();
        var report = new ApprovedQuery("SELECT count(*) FROM banking.loans WHERE principal > :amount",
                Map.of("amount", 0), List.of("banking.loans"));
        var failure = assertThrows(Decision.class, () -> constrained.execute(report, employee, 5,
                () -> read.set(true)));
        assertEquals("QUERY_TOO_EXPENSIVE", failure.code());
        assertFalse(read.get());
        assertEquals(1, constrained.execute(new ApprovedQuery("SELECT 1", Map.of()), employee, 1).rowCount());
    }

    @Test
    void postgresCancelsLongRunningStatement() {
        var failure =
                assertThrows(
                        DataAccessException.class, () -> scalar("SELECT pg_sleep(3)", employee));
        var sqlError =
                assertInstanceOf(java.sql.SQLException.class, failure.getMostSpecificCause());
        assertEquals("57014", sqlError.getSQLState());
    }

    @Test
    void databaseErrorEndsTheTransactionAndNextUserGetsFreshScope() {
        assertThrows(DataAccessException.class, () -> scalar("SELECT 1/0", customer));
        assertEquals(
                0L,
                scalar("SELECT count(*) FROM banking.loans WHERE borrower_id <> 102", coHolder));
        assertEquals(
                2L,
                scalar(
                        "SELECT count(*) FROM banking.card_payments WHERE status = 'POSTED' AND"
                                + " posted_on < DATE '2026-02-01'",
                        customer));
    }

    private Object scalar(String sql, UserScope scope) {
        return executor.execute(new ApprovedQuery(sql, Map.of()), scope, 1).rows().get(0).get(0);
    }
}
