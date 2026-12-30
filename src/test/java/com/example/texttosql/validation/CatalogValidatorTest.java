package com.example.texttosql.validation;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.CatalogException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

class CatalogValidatorTest {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final CatalogValidator validator = new CatalogValidator();

    @ParameterizedTest
    @ValueSource(strings = {"banking-v1", "banking-v2", "travel-v1", "library-v1"})
    void acceptsSuppliedPackages(String name) throws IOException {
        DomainCatalog catalog = mapper.treeToValue(sample(name), DomainCatalog.class);
        assertDoesNotThrow(() -> validator.validate(catalog));
    }

    @Test
    void acceptsAReverseScopeEdgeAndAnOutOfOrderConnectedJoinGraph() throws IOException {
        ObjectNode json = sample("banking-v1");
        replace(
                json,
                "/businessDefinitions/4/joins",
                List.of(
                        "deposits_to_accounts",
                        "loans_to_branches",
                        "accounts_to_branches",
                        "monthly_targets_to_branches"));
        DomainCatalog catalog = mapper.treeToValue(json, DomainCatalog.class);
        assertDoesNotThrow(() -> validator.validate(catalog));
    }

    @Test
    void rejectsAbsentPackage() {
        assertThrows(CatalogException.class, () -> validator.validate(null));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidEdits")
    void rejectsInconsistentCatalogs(String pointer, Object value) throws IOException {
        ObjectNode json = sample("banking-v1");
        replace(json, pointer, value);
        DomainCatalog catalog = mapper.treeToValue(json, DomainCatalog.class);
        assertThrows(CatalogException.class, () -> validator.validate(catalog));
    }

    static Stream<Arguments> invalidEdits() {
        return Stream.of(
                arguments("/domain/id", "mixed Case"),
                arguments("/domain/name", " "),
                arguments("/sourceRef", "jdbc:private"),
                arguments("/schema", "banking.public"),
                arguments("/version", 0),
                arguments("/dialect", "OTHER"),
                arguments("/tables", List.of()),
                arguments("/tables/0/name", "branch table"),
                arguments("/tables/0/name", "customers"),
                arguments("/tables/1/synonyms", List.of(" EMI ")),
                arguments("/tables/0/columns/1/name", "bank_id"),
                arguments("/tables/0/columns/1/nullable", true),
                arguments("/tables/0/columns/2/type", "CUSTOM_TYPE"),
                arguments("/tables/2/columns/5/type", "NUMERIC(3,6)"),
                arguments("/tables/2/columns/3/values", List.of("OPEN", "OPEN")),
                arguments("/tables/0/primaryKey", List.of("bank_id", "unknown")),
                arguments("/tables/0/primaryKey", List.of("branch_id")),
                arguments("/relationships/0/id", "loans_to_cards"),
                arguments("/relationships/0/fromColumns", List.of("branch_id")),
                arguments("/relationships/0/fromTable", "accounts_copy"),
                arguments("/relationships/0/toColumns", List.of("bank_id", "nonexistent")),
                arguments("/relationships/0/fromColumns", List.of("branch_id", "bank_id")),
                arguments("/relationships/0/fromColumns", List.of("bank_id", "kind")),
                arguments("/relationships/0/toColumns", List.of("bank_id", "name")),
                arguments("/relationships/0/type", "MANY_TO_MANY"),
                arguments("/relationships/10/optional", false),
                arguments("/security/maximumRows", 0),
                arguments("/security/tenantColumn", "missing"),
                arguments("/security/roles", List.of()),
                arguments("/security/roles/0/role", "EMPLOYEE"),
                arguments("/security/roles/0/mode", "UNRESTRICTED"),
                arguments("/security/roles/0/grants/0/scopeColumn", "customers.name"),
                arguments("/security/roles/0/grants/0/scopeColumn", "customers.bank_id"),
                arguments("/security/roles/0/grants/2/via", List.of("loan_path_missing")),
                arguments("/security/roles/0/grants/2/via", List.of("accounts_to_branches")),
                arguments("/security/roles/0/grants/2/via", List.of()),
                arguments("/security/roles/0/grants/2/scopeColumn", "customers.customer_id"),
                arguments(
                        "/security/roles/0/grants/2/via",
                        List.of(
                                "installments_to_loans",
                                "installments_to_loans",
                                "installments_to_loans")),
                arguments("/security/roles/0/grants/0/table", "cards"),
                arguments("/security/roles/1/allowedGroupings", List.of("customers.name")),
                arguments("/security/roles/1/allowedGroupings", List.of("loans.borrower_id")),
                arguments("/security/roles/1/allowedGroupings", List.of("loans.unknown")),
                arguments("/businessDefinitions/1/id", "issued_loans"),
                arguments("/businessDefinitions/1/synonyms", List.of("  New   LOANS  ")),
                arguments("/businessDefinitions/0/category", "UNKNOWN"),
                arguments("/businessDefinitions/0/roles", List.of("UNREGISTERED")),
                arguments("/businessDefinitions/0/grain", List.of("loan_id")),
                arguments("/businessDefinitions/0/dateColumn", "principal"),
                arguments("/businessDefinitions/1/valueColumn", "kind"),
                arguments("/businessDefinitions/1/aggregation", "CUSTOM"),
                arguments("/businessDefinitions/2/filters/0/value", "UNKNOWN"),
                arguments("/businessDefinitions/2/filters/0/op", "RAW_SQL"),
                arguments("/businessDefinitions/2/filters/0/column", "nonexistent"),
                arguments("/businessDefinitions/2/filters/0/value", List.of("POSTED")),
                arguments("/businessDefinitions/3/filters/0/value", "FIXED_DEPOSIT"),
                arguments("/businessDefinitions/3/filters/0/value", List.of("UNKNOWN")),
                arguments(
                        "/businessDefinitions/0/filters",
                        List.of(Map.of("column", "principal", "op", "EQ", "value", "100"))),
                arguments(
                        "/businessDefinitions/0/filters",
                        List.of(
                                Map.of(
                                        "column",
                                        "disbursed_on",
                                        "op",
                                        "EQ",
                                        "value",
                                        "2026-02-30"))),
                arguments("/businessDefinitions/0/filters/0/value", 1),
                arguments(
                        "/businessDefinitions/0/filters",
                        List.of(Map.of("column", "principal", "op", "EQ", "value", 12.345))),
                arguments(
                        "/businessDefinitions/0/filters",
                        List.of(
                                Map.of(
                                        "column",
                                        "principal",
                                        "op",
                                        "EQ",
                                        "value",
                                        10000000000000000L))),
                arguments(
                        "/businessDefinitions/0/filters",
                        List.of(Map.of("column", "loan_id", "op", "EQ", "value", 123.4))),
                arguments("/tables/5/columns/4/values", List.of("12345")),
                arguments("/businessDefinitions/4/joins", List.of("monthly_targets_to_branches")),
                arguments("/businessDefinitions/4/numerators", Map.of("LOAN_COUNT", "target_rate")),
                arguments("/businessDefinitions/6/requires", List.of("posted_inflows")),
                arguments("/businessDefinitions/7/choices", List.of("issued_loans", "loan_value")),
                arguments("/businessDefinitions/2/joins", List.of("unknown_path")),
                arguments("/businessDefinitions/2/joins", List.of("loans_to_branches")),
                arguments("/businessDefinitions/4/numerators", Map.of("LOAN_COUNT", "missing")),
                arguments("/businessDefinitions/4/denominator", "metric"),
                arguments("/businessDefinitions/4/periodUnit", "LIFETIME"),
                arguments("/businessDefinitions/5/dateComparison", "unknown"),
                arguments("/businessDefinitions/6/compareToZero", "unknown"),
                arguments("/businessDefinitions/5/eventDateColumn", "amount"),
                arguments("/businessDefinitions/5/eventStatus", "INVALID"),
                arguments("/businessDefinitions/5/roles", List.of("EMPLOYEE")),
                arguments("/businessDefinitions/6/requires", List.of("missing")),
                arguments("/businessDefinitions/6/requires", List.of("overdue")),
                arguments("/businessDefinitions/5/requires", List.of("overdue")),
                arguments("/businessDefinitions/7/choices", List.of("posted_inflows", "missing")),
                arguments("/businessDefinitions/7/choices", List.of("deposit_openings")),
                arguments("/businessDefinitions/7/clarification", " "));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "/domain",
                "/domain/id",
                "/sourceRef",
                "/dialect",
                "/schema",
                "/tables",
                "/tables/0/columns",
                "/tables/0/columns/0/sensitive",
                "/tables/0/columns/0/nullable",
                "/tables/0/primaryKey",
                "/relationships/0/optional",
                "/relationships/0/fromColumns",
                "/businessDefinitions",
                "/businessDefinitions/0/term",
                "/businessDefinitions/0/roles",
                "/businessDefinitions/1/valueColumn",
                "/businessDefinitions/2/filters/0/value",
                "/security",
                "/security/tenantClaim",
                "/security/roles/0/scopeClaim",
                "/security/roles/0/grants",
                "/security/roles/0/grants/0/via",
                "/security/roles/0/grants/0/scopeColumn"
            })
    void rejectsOmittedProperties(String pointer) throws IOException {
        ObjectNode json = sample("banking-v1");
        int index = pointer.lastIndexOf('/');
        ObjectNode parent = (ObjectNode) json.at(pointer.substring(0, index));
        parent.remove(pointer.substring(index + 1));
        assertThrows(
                CatalogException.class,
                () -> validator.validate(mapper.treeToValue(json, DomainCatalog.class)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/version", "/security/maximumRows"})
    void missingPrimitiveFieldsFailDuringJsonBinding(String pointer) throws IOException {
        ObjectNode json = sample("banking-v1");
        int index = pointer.lastIndexOf('/');
        ObjectNode parent = (ObjectNode) json.at(pointer.substring(0, index));
        parent.remove(pointer.substring(index + 1));
        assertThrows(
                MismatchedInputException.class,
                () -> mapper.treeToValue(json, DomainCatalog.class));
    }

    private ObjectNode sample(String name) throws IOException {
        return (ObjectNode) mapper.readTree(Files.readString(Path.of("samples", name + ".json")));
    }

    private void replace(ObjectNode json, String pointer, Object value) {
        int index = pointer.lastIndexOf('/');
        ObjectNode parent = (ObjectNode) json.at(pointer.substring(0, index));
        parent.set(pointer.substring(index + 1), mapper.valueToTree(value));
    }
}
