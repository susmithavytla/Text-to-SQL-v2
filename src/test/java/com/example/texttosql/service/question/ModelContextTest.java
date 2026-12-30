package com.example.texttosql.service.question;

import static org.junit.jupiter.api.Assertions.*;

import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

class ModelContextTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final UserScope owner =
            new UserScope("private-login", "CUSTOMER", 1, 101L, null, "banking");
    private final UserScope employee =
            new UserScope("private-staff", "EMPLOYEE", 1, null, 10L, "banking");
    private final ModelContext metadata =
            new ModelContext(
                    samples(new SafeQueryExecutor("jdbc:postgresql://localhost", "")),
                    json);

    @Test
    void contextContainsOnlyTheAuthenticatedRolesMetadata() throws Exception {
        var data = catalog("banking-v2");
        var view = json.valueToTree(metadata.build(data, owner, false));
        assertEquals("banking", view.get("domainId").asString());
        assertEquals(2, view.get("version").asInt());
        assertEquals(9, view.get("tables").size());
        assertEquals("DETAIL_AND_AGGREGATE", view.get("mode").asString());
        assertEquals("CUSTOMER", view.get("role").asString());
        assertEquals(200, view.get("maximumRows").asInt());
        assertTrue(find(view.get("tables"), "name", "accounts").get("synonyms").size() > 0);
        var issued = find(view.get("businessDefinitions"), "id", "issued_loans");
        assertEquals("CARD", issued.at("/filters/1/value").asString());
        assertTrue(issued.has("definition"));
        var payments = find(view.get("relationships"), "id", "emi_payments_to_installments");
        assertEquals(3, payments.get("fromColumns").size());
        assertEquals(3, payments.get("toColumns").size());
        assertTrue(payments.has("optional"));
        var key = column(view, "loans", "loan_id");
        assertTrue(key.get("joinOnly").asBoolean());
        assertTrue(key.get("sensitive").asBoolean());
        assertFalse(key.has("description") || key.has("examples") || key.has("values"));
        var kind = column(view, "loans", "kind");
        assertEquals("TEXT", kind.get("type").asString());
        assertFalse(kind.get("nullable").asBoolean());
        assertTrue(kind.has("description"));
        assertFalse(kind.has("examples"));
        String snapshot = json.writeValueAsString(view);
        for (String absent :
                List.of(
                        "private-login",
                        "subjectId",
                        "tenantId",
                        "unitId",
                        "last4",
                        "EMPLOYEE",
                        "monthly_targets",
                        "target_rate",
                        "loan_value",
                        "banking_read")) assertFalse(snapshot.contains(absent), absent);
    }

    @Test
    void draftDropsUnneededLibraryTableJoinAndRuleWithoutChangingInterpretation() throws Exception {
        var library = catalog("library-v1");
        var staff = new UserScope("staff", "LIBRARIAN", 9, null, 31L, "library");
        var full = json.valueToTree(metadata.build(library, staff, false));
        var plan =
                plan(
                        library,
                        staff,
                        """
                {"status":"RESOLVED","operation":"COUNT","table":"checkouts",
                 "metric":"open_checkouts","from":"2026-01-01","until":"2026-02-01"}
                """);
        var draft = json.valueToTree(metadata.build(library, staff, false, plan));
        assertEquals(Set.of("checkouts"), names(draft.get("tables"), "name"));
        assertTrue(draft.get("relationships").isEmpty());
        assertEquals(Set.of("open_checkouts"), names(draft.get("businessDefinitions"), "id"));
        assertTrue(draft.at("/businessDefinitions/0/joins").isEmpty());
        assertFalse(draft.toString().contains("book_no"));
        assertFalse(draft.toString().contains("books.genre"));
        assertEquals("OPEN", draft.at("/businessDefinitions/0/filters/0/value").asString());
        assertEquals(2, full.get("businessDefinitions").size());
        assertEquals(full, json.valueToTree(metadata.build(library, staff, false)));
    }

    @Test
    void draftUsesOnlyTheChosenNumeratorAndItsCompletePath() throws Exception {
        var bank = catalog("banking-v2");
        var plan =
                plan(
                        bank,
                        employee,
                        """
                {"status":"RESOLVED","operation":"CALCULATE","table":"monthly_targets",
                 "metric":"target_rate","component":"LOAN_COUNT","fields":["monthly_targets.target"],
                 "joins":["loans_to_branches","monthly_targets_to_branches"],
                 "from":"2026-01-01","until":"2026-02-01"}
                """);
        var draft = json.valueToTree(metadata.build(bank, employee, false, plan));
        assertEquals(
                Set.of("monthly_targets", "loans", "branches"), names(draft.get("tables"), "name"));
        var rules = draft.get("businessDefinitions");
        assertEquals(Set.of("target_rate", "issued_loans"), names(rules, "id"));
        var target = find(rules, "id", "target_rate");
        assertEquals(json.readTree("{\"LOAN_COUNT\":\"issued_loans\"}"), target.get("numerators"));
        assertEquals(Set.copyOf(plan.intent.joins()), names(draft.get("relationships"), "id"));
        assertEquals(
                Set.copyOf(plan.intent.joins()),
                target.get("joins")
                        .valueStream()
                        .map(JsonNode::asString)
                        .collect(Collectors.toSet()));
        assertEquals("CARD", find(rules, "id", "issued_loans").at("/filters/1/value").asString());
        assertFalse(draft.toString().contains("DEPOSIT_AMOUNT"));
        assertThrows(Decision.class, () -> metadata.build(bank, owner, true, plan));
        assertThrows(
                Decision.class, () -> metadata.build(catalog("banking-v1"), employee, true, plan));
    }

    @Test
    void draftKeepsTemporalDependenciesAndNoUnrelatedRulesForDetail() throws Exception {
        var bank = catalog("banking-v1");
        var overdue =
                plan(
                        bank,
                        owner,
                        """
                {"status":"RESOLVED","operation":"CALCULATE","table":"installments",
                 "metric":"overdue","fields":["loans.kind","installments.emi_no","installments.due_on"],
                 "joins":["installments_to_loans","emi_payments_to_installments"],"asOf":"2026-01-31"}
                """);
        var draft = json.valueToTree(metadata.build(bank, owner, false, overdue));
        assertEquals(Set.of("overdue", "emi_as_of"), names(draft.get("businessDefinitions"), "id"));
        assertEquals(
                Set.of("loans", "installments", "emi_payments"),
                names(draft.get("tables"), "name"));
        var edge = find(draft.get("relationships"), "id", "emi_payments_to_installments");
        assertEquals(3, edge.get("fromColumns").size());
        assertTrue(column(draft, "emi_payments", "loan_id").get("joinOnly").asBoolean());

        var detail =
                plan(
                        bank,
                        owner,
                        """
                {"status":"RESOLVED","operation":"DETAIL","table":"accounts","fields":["accounts.balance"]}
                """);
        var onlyAccounts = json.valueToTree(metadata.build(bank, owner, false, detail));
        assertEquals(Set.of("accounts"), names(onlyAccounts.get("tables"), "name"));
        assertTrue(onlyAccounts.get("businessDefinitions").isEmpty());
        assertTrue(onlyAccounts.get("relationships").isEmpty());
    }

    private QueryPlan plan(DomainCatalog catalog, UserScope scope, String serialized) {
        return QueryPlan.validate(catalog, scope, json.readValue(serialized, QueryIntent.class));
    }

    private Set<String> names(JsonNode rows, String key) {
        return rows.valueStream().map(row -> row.get(key).asString()).collect(Collectors.toSet());
    }

    @Test
    void differentDomainRoleAndSensitiveRuleReferencesAreRejectedOrOmitted() throws Exception {
        var data = catalog("banking-v1");
        var wrong = new UserScope("private", "UNKNOWN", 1, 101L, null, "banking");
        assertThrows(Decision.class, () -> metadata.build(data, wrong, false));
        assertThrows(Decision.class, () -> metadata.build(catalog("travel-v1"), owner, false));
        ObjectNode changed = (ObjectNode) json.valueToTree(data);
        var loans = find(changed.get("tables"), "name", "loans");
        ((ObjectNode) find(loans.get("columns"), "name", "disbursed_on")).put("sensitive", true);
        var modified = json.treeToValue(changed, DomainCatalog.class);
        String snapshot = json.writeValueAsString(metadata.build(modified, employee, false));
        assertFalse(snapshot.contains("disbursed_on"));
        assertFalse(snapshot.contains("issued_loans"));
        assertFalse(snapshot.contains("target_rate"));
    }

    @Test
    void samplingFailsClosedWhenThereIsNoDatabaseCredential() throws Exception {
        assertThrows(
                org.springframework.dao.DataAccessException.class,
                () -> metadata.build(catalog("banking-v2"), owner, true));
    }

    @Test
    void hiddenCategoryCannotLeakViaItsFilterOrDependentRules() throws Exception {
        ObjectNode catalog = (ObjectNode) json.valueToTree(catalog("banking-v1"));
        ((ObjectNode) column(catalog, "deposits", "status"))
                .put("sensitive", true)
                .putArray("values")
                .add("PRIVATE_LITERAL");
        var rule = find(catalog.get("businessDefinitions"), "id", "posted_inflows");
        ((ObjectNode) rule.at("/filters/0")).put("value", "PRIVATE_LITERAL");
        var view =
                json.valueToTree(
                        metadata.build(
                                json.treeToValue(catalog, DomainCatalog.class), owner, false));
        String payload = json.writeValueAsString(view);
        assertFalse(payload.contains("PRIVATE_LITERAL"));
        assertFalse(payload.contains("posted_inflows"));
        assertFalse(payload.contains("deposit_choice"));
        assertTrue(payload.contains("deposit_openings"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "QUERY_DB_PASSWORD", matches = ".+")
    void newSchemaUsesItsOwnRulesGroupingAndScopedExamples() throws Exception {
        var library = catalog("library-v1");
        var staff = new UserScope("private-librarian", "LIBRARIAN", 9, null, 32L, "library");
        var view = json.valueToTree(databaseContext().build(library, staff, true));
        assertEquals("library", view.get("schema").asString());
        assertEquals(100, view.get("maximumRows").asInt());
        assertEquals(List.of("HISTORY"), values(column(view, "books", "genre")));
        assertEquals(List.of("KIOSK"), values(column(view, "checkouts", "channel")));
        assertFalse(column(view, "checkouts", "status").has("examples"));
        var definition = find(view.get("businessDefinitions"), "id", "completed_returns");
        assertEquals("returned_on", definition.get("dateColumn").asString());
        assertEquals("checkouts_to_books", definition.at("/joins/0").asString());
        assertFalse(json.writeValueAsString(view).contains("banking"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "QUERY_DB_PASSWORD", matches = ".+")
    void actualExamplesRespectRlsDeclaredEnumsGroupingAndDifferentTenants() throws Exception {
        var context = databaseContext();
        var bank = catalog("banking-v1");
        var a = json.valueToTree(context.build(bank, employee, true));
        var b =
                json.valueToTree(
                        context.build(
                                bank,
                                new UserScope("other", "EMPLOYEE", 1, null, 20L, "banking"),
                                true));
        assertEquals(3, column(a, "loans", "kind").get("examples").size());
        assertEquals(List.of("AUTO"), values(column(b, "loans", "kind")));
        assertFalse(column(a, "loans", "principal").has("examples"));
        assertFalse(column(a, "accounts", "kind").has("examples"));
        assertFalse(column(a, "deposits", "status").has("examples"));
        var otherBank =
                json.valueToTree(
                        context.build(
                                bank,
                                new UserScope("private", "CUSTOMER", 2, 101L, null, "banking"),
                                true));
        assertEquals(List.of("HOME"), values(column(otherBank, "loans", "kind")));
        var personal = json.valueToTree(context.build(bank, owner, true));
        assertEquals(
                List.of("PRIMARY", "SOLE"), values(column(personal, "account_holders", "role")));
        assertFalse(column(personal, "accounts", "balance").has("examples"));
        ObjectNode changed = (ObjectNode) json.valueToTree(bank);
        var payments = (ObjectNode) column(changed, "card_payments", "status");
        payments.putArray("values").add("POSTED").add("UNSEEN");
        var filtered =
                json.valueToTree(
                        context.build(json.treeToValue(changed, DomainCatalog.class), owner, true));
        assertEquals(List.of("POSTED"), values(column(filtered, "card_payments", "status")));
    }

    private static SampleValues samples(SafeQueryExecutor executor) {
        return new SampleValues(new QueryMcp(new SqlGuard(), executor, new QueryBudget(120,600,2,8,16)));
    }

    private ModelContext databaseContext() {
        var executor =
                new SafeQueryExecutor(
                        System.getenv("TEST_DB_URL"), System.getenv("QUERY_DB_PASSWORD"));
        return new ModelContext(samples(executor), json);
    }

    private DomainCatalog catalog(String file) throws Exception {
        return json.readValue(
                Files.readString(Path.of("samples", file + ".json")), DomainCatalog.class);
    }

    private List<String> values(JsonNode col) {
        return col.get("examples").valueStream().map(JsonNode::asString).toList();
    }

    private JsonNode column(JsonNode view, String table, String col) {
        return find(find(view.get("tables"), "name", table).get("columns"), "name", col);
    }

    private JsonNode find(JsonNode nodes, String key, String value) {
        for (var node : nodes) if (value.equals(node.get(key).asString())) return node;
        throw new AssertionError("Missing " + value);
    }
}
