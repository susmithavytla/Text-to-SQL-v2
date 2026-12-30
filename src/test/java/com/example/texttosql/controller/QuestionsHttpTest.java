package com.example.texttosql.controller;

import static org.junit.jupiter.api.Assertions.*;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.example.texttosql.DatabaseLogins;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.model=offline", "app.report-mcp.enabled=true", "app.demo-catalogs=false"})
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "QUERY_DB_PASSWORD", matches = ".+")
class QuestionsHttpTest {
    private static final String PWD = DatabaseLogins.PASSWORD;
    private final JsonMapper json = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newHttpClient();
    @LocalServerPort int port;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry r) {
        DatabaseLogins.configure(r);
    }

    @Test
    void accessDecisionsBeforeExecution() throws Exception {
        assertEquals(401, send(null, "/ask.html", null, true).statusCode());
        assertEquals(200, send("customer", "/ask.html", null, true).statusCode());
        assertEquals(403, send("admin", "/api/questions/context", null, true).statusCode());
        assertEquals(403, send("employee", "/api/domains/banking", null, true).statusCode());
        assertEquals(403, send("customer", "/api/questions", "{}", false).statusCode());
        assertEquals(
                400,
                send(
                                "customer",
                                "/api/questions",
                                "{\"domainId\":\"banking\",\"question\":\"my"
                                        + " loans\",\"role\":\"EMPLOYEE\"}",
                                true)
                        .statusCode());
        assertEquals(
                403,
                ask("customer", "travel", "Confirmed bookings in January 2026", 403)
                        .get("httpStatus")
                        .asInt());
    }

    @Test
    void runtimeLoginCanOnlySeeItsOwnBranchAndCannotRecoverOldConversationAfterRevocation()
            throws Exception {
        publish("banking-v1", 200);
        String user = "staff" + UUID.randomUUID().toString().replace("-", "").substring(0, 15);
        String path = "/api/admin/users";
        var body =
                json.writeValueAsString(
                        Map.of(
                                "username",
                                user,
                                "password",
                                PWD,
                                "domainId",
                                "banking",
                                "role",
                                "EMPLOYEE",
                                "tenantId",
                                1,
                                "unitId",
                                20));
        assertEquals(201, send("admin", path, body, true).statusCode());
        String question = "How many loans did we issue in January 2026?";
        var first = ask(user, "banking", question, 200);
        assertEquals("1", normalized(first.at("/result/rows")));
        String prior = first.path("conversationId").asString();
        assertTrue(ask(user, "banking", question, 200).at("/execution/cacheHit").asBoolean());
        assertEquals(403, send(user, "/api/admin/users", body, true).statusCode());
        ask(user, "travel", question, 403);
        String status = path + "/" + user + "/status";
        assertEquals(204, send("admin", status, "{\"enabled\":false}", true).statusCode());
        assertEquals(401, send(user, "/api/questions/context", null, true).statusCode());
        assertEquals(204, send("admin", status, "{\"enabled\":true}", true).statusCode());
        follow(user, "banking", "What about February?", prior, 409);
        assertFalse(ask(user, "banking", question, 200).at("/execution/cacheHit").asBoolean());
    }

    @Test
    void followUpsAreExplicitScopedAndIndependentAcrossDomains() throws Exception {
        publish("banking-v1", 200);
        publish("travel-v1", 200);
        String parent = "How many loans did we issue in January 2026?";
        String feb = "What about February?";
        String group = "Break that down by loan type.";
        var first = ask("employee", "banking", parent, 200);
        String id = first.get("conversationId").asString();
        assertEquals(id, UUID.fromString(id).toString());
        assertTrue(names(first.get("followUpExamples")).contains(feb));
        assertEquals("4", normalized(first.at("/result/rows")));
        for (String user : List.of("employee2", "customer", "traveler")) {
            var denied = follow(user, user.equals("traveler") ? "travel" : "banking", feb, id, 409);
            assertEquals("CONVERSATION_UNAVAILABLE", denied.get("code").asString());
        }
        follow("employee", "banking", "Show borrower_id 101", id, 403);
        follow("employee", "banking", "Delete everything", id, 422);
        follow("employee", "banking", "Something unrecorded", id, 422);
        var next = follow("employee", "banking", feb, id, 200);
        assertEquals("1", normalized(next.at("/result/rows")));
        assertEquals("2026-02-01", next.at("/parameters/p0").asString());
        assertNotEquals(id, next.get("conversationId").asString());
        follow("employee", "banking", feb, id, 409);
        var third =
                follow("employee", "banking", group, next.get("conversationId").asString(), 200);
        assertEquals("AUTO|1", normalized(third.at("/result/rows")));
        assertEquals("2026-02-01", third.at("/parameters/p0").asString());
        assertEquals("UNSUPPORTED", ask("employee", "banking", feb, 422).get("code").asString());

        // A cache hit creates a separate conversation. The same phrase can refer to a different
        // metric.
        var repeated = ask("employee", "banking", parent, 200);
        assertTrue(repeated.at("/execution/cacheHit").asBoolean());
        assertNotEquals(id, repeated.get("conversationId").asString());
        var duplicate =
                follow("employee", "banking", feb, repeated.get("conversationId").asString(), 200);
        assertFalse(duplicate.at("/execution/cacheHit").asBoolean());
        var deposits =
                ask(
                        "employee",
                        "banking",
                        "What was the total deposit amount in January 2026?",
                        200);
        var amount =
                follow("employee", "banking", feb, deposits.get("conversationId").asString(), 200);
        assertEquals("750", normalized(amount.at("/result/rows")));
        var loans = ask("customer", "banking", "Show my loans", 200);
        var card =
                follow(
                        "customer",
                        "banking",
                        "Only credit card loans.",
                        loans.get("conversationId").asString(),
                        200);
        assertEquals(1, card.at("/result/rowCount").asInt());
        assertEquals("CARD", card.at("/result/rows/0/0").asString());
        var travel = ask("traveler", "travel", "How many confirmed bookings in January 2026?", 200);
        var bookings =
                follow("traveler", "travel", feb, travel.get("conversationId").asString(), 200);
        assertEquals("1", normalized(bookings.at("/result/rows")));
        assertTrue(bookings.get("sql").asString().contains("travel."));
        publish("banking-v2", 200);
        follow("employee", "banking", group, duplicate.get("conversationId").asString(), 409);
    }

    @Test
    void followUpCanAddAnApprovedJoinAndCarryItIntoTheNextPeriod() throws Exception {
        publish("banking-v1", 200);
        String question = "What was the total deposit amount in January 2026?";
        for (var login : List.of("employee", "employee2", "customer", "customer2")) {
            var initial = ask(login, "banking", question, 200);
            assertTrue(initial.get("relationshipsUsed").isEmpty());
            assertEquals(
                    switch (login) {
                        case "employee2" -> "8000";
                        case "customer" -> "15000";
                        default -> "20000";
                    },
                    normalized(initial.at("/result/rows")));
            var savings =
                    follow(
                            login,
                            "banking",
                            "Only savings accounts.",
                            initial.path("conversationId").asString(),
                            200);
            assertEquals(
                    login.equals("employee2") ? "0" : "15000",
                    normalized(savings.at("/result/rows")));
            var february =
                    follow(
                            login,
                            "banking",
                            "What about February?",
                            savings.path("conversationId").asString(),
                            200);
            assertEquals(
                    login.equals("employee2") ? "0" : "750",
                    normalized(february.at("/result/rows")));
            for (var answer : List.of(savings, february)) {
                assertEquals(Set.of("deposits", "accounts"), names(answer.get("tablesUsed")));
                assertEquals(
                        Set.of("deposits_to_accounts"), names(answer.get("relationshipsUsed")));
                assertTrue(answer.get("parameters").toString().contains("SAVINGS"));
                assertTrue(answer.get("parameters").toString().contains("POSTED"));
            }
        }
        var january =
                ask("employee", "banking", "Did we meet our loan target in January 2026?", 200);
        var february =
                follow(
                        "employee",
                        "banking",
                        "What about February?",
                        january.path("conversationId").asString(),
                        200);
        assertEquals("4|4|100|true", normalized(january.at("/result/rows")));
        var target = february.at("/result/rows/0");
        assertEquals(4, target.size());
        assertEquals(1, target.get(0).asInt());
        for (int i = 1; i < 4; i++) assertTrue(target.get(i).isNull());
        assertEquals(
                Set.of("branches", "loans", "monthly_targets"), names(february.get("tablesUsed")));
        assertEquals("CALCULATION_UNAVAILABLE", february.at("/relevance/reasonCodes/0").asString());
    }

    @Test
    void clientCannotSupplyMemoryOrMalformedHandles() throws Exception {
        for (String extra :
                List.of(
                        "\"previousIntent\":{}",
                        "\"conversationId\":42",
                        "\"conversationId\":\"bad\"",
                        "\"conversationId\":\"\"",
                        "\"conversationId\":false",
                        "\"conversationId\":{}")) {
            var body = "{\"domainId\":\"banking\",\"question\":\"Follow up\"," + extra + "}";
            assertEquals(400, send("employee", "/api/questions", body, true).statusCode(), body);
        }
    }

    private JsonNode follow(String user, String domain, String question, String id, int status)
            throws Exception {
        var body =
                json.writeValueAsString(
                        Map.of("domainId", domain, "question", question, "conversationId", id));
        var response = send(user, "/api/questions", body, true);
        assertEquals(status, response.statusCode(), response.body());
        var answer = json.readTree(response.body());
        assertFalse(response.body().contains(id));
        assertEquals(0, answer.at("/execution/embeddingCalls").asInt());
        if (status == 200) {
            assertTrue(answer.at("/execution/sqlValidated").asBoolean());
            assertTrue(answer.at("/execution/executed").asBoolean());
        } else {
            assertFalse(answer.has("conversationId"));
            assertFalse(answer.at("/execution/executed").asBoolean());
            if (status == 409) assertEquals(0, answer.at("/execution/modelCalls").asInt());
        }
        return answer;
    }

    @Test
    void unsupportedBusinessMetricCannotReturnASubstituteReport() throws Exception {
        for (String version : java.util.List.of("banking-v1", "banking-v2")) {
            publish(version, 200);
            var answer = ask("employee", "banking",
                    "What was our branch's net interest margin in January 2026?", 422);
            assertEquals("UNSUPPORTED", answer.get("code").asString());
            assertEquals("REJECTED", answer.get("status").asString());
            assertFalse(answer.at("/execution/executed").asBoolean());
            assertFalse(answer.at("/execution/sqlValidated").asBoolean());
            assertTrue(answer.get("sql").asString().isBlank());
            for (String field : java.util.List.of("/parameters", "/tablesUsed", "/relationshipsUsed",
                    "/businessDefinitionsApplied", "/result/rows", "/result/columns")) {
                assertTrue(answer.at(field).isEmpty(), field);
            }
        }
    }

    @Test
    void questionsTrackThePublishedVersion() throws Exception {
        publish("banking-v1", 200);
        publish("travel-v1", 200);
        for (JsonNode example : json.readTree(Files.readString(Path.of("docs/golden.json")))) {
            String question = example.get("question").asString();
            JsonNode doc =
                    ask(
                            example.get("user").asString(),
                            example.get("domain").asString(),
                            question,
                            example.get("httpStatus").asInt());
            assertEquals(example.get("status").asString(), doc.get("status").asString(), question);
            assertEquals(
                    example.get("expectedExecution").asBoolean(),
                    doc.at("/execution/executed").asBoolean(),
                    question);
            if (example.get("expectedExecution").asBoolean()) {
                assertEquals(
                        example.get("expectedRows").asString(),
                        normalized(doc.at("/result/rows")),
                        question);
                assertEquals(names(example.get("tables")), names(doc.get("tablesUsed")), question);
                assertEquals(
                        names(example.get("rules")),
                        names(doc.get("businessDefinitionsApplied")),
                        question);
                assertTrue(doc.at("/execution/sqlValidated").asBoolean(), question);
                assertEquals(
                        names(example.path("relationships")),
                        names(doc.get("relationshipsUsed")),
                        question);
                if (example.get("expectedRows").asString().isEmpty()) {
                    assertEquals(0, doc.at("/result/rowCount").asInt(), question);
                    assertFalse(doc.get("warnings").isEmpty(), question);
                }
                assertTrue(doc.at("/confidence/score").asDouble() >= 0.75);
                assertTrue(doc.at("/relevance/score").asDouble() > 0);
                assertFalse(doc.at("/explanation/resultSummary").asString().isBlank());
                assertFalse(doc.get("sql").asString().contains("borrower_id"));
            } else {
                boolean clarification =
                        "CLARIFICATION_REQUIRED".equals(doc.get("status").asString());
                assertEquals(
                        clarification ? 0.30 : 0.0,
                        doc.at("/confidence/score").asDouble(),
                        question);
                assertEquals("LOW", doc.at("/confidence/level").asString(), question);
                if (example.has("expectedClarification"))
                    assertEquals(
                            example.get("expectedClarification").asString(),
                            doc.get("message").asString(),
                            question);
                assertEquals(0, doc.at("/result/rowCount").asInt());
                assertTrue(doc.get("sql").asString().isEmpty());
            }
        }
        for (String period : List.of("January 2026", "February 2026")) {
            var noGoal =
                    ask(
                            "employee2",
                            "banking",
                            "Did we meet our loan target in " + period + "?",
                            200);
            boolean january = period.equals("January 2026");
            var actual = noGoal.at("/result/rows/0/0");
            assertTrue(actual.isNumber());
            assertEquals(january ? 1 : 0, actual.asInt());
            var target = noGoal.at("/result/rows/0/1");
            if (january) assertTrue(target.isNumber() && target.asDouble() == 0);
            else assertTrue(target.isNull());
            assertTrue(noGoal.at("/result/rows/0/2").isNull());
            assertTrue(noGoal.at("/result/rows/0/3").isNull());
            assertEquals(0.73, noGoal.at("/relevance/score").asDouble());
            assertEquals(
                    "CALCULATION_UNAVAILABLE", noGoal.at("/relevance/reasonCodes/0").asString());
            assertFalse(noGoal.get("warnings").isEmpty());
        }
        var card = ask("customer", "banking", "Show my loans on credit card", 200);
        assertEquals("CARD", card.at("/result/rows/0/0").asString());
        assertEquals(1, card.at("/result/rowCount").asInt());
        publish("banking-v2", 200);
        var count = ask("employee", "banking", "How many loans did we issue in January 2026?", 200);
        assertEquals(3, count.at("/result/rows/0/0").asInt());
        assertTrue(count.get("parameters").toString().contains("CARD"));
        publish("banking-v2", 1);
        var list = ask("customer", "banking", "Show my loans", 200);
        assertTrue(list.at("/execution/truncated").asBoolean());
        assertEquals("ROW_LIMIT", list.at("/relevance/reasonCodes/0").asString());
        assertEquals("MEDIUM", list.at("/relevance/level").asString());
        assertEquals(1, list.at("/result/rowCount").asInt());
    }

    @Test
    void overviewUsesTheAuthenticatedScopeAndActivePolicy() throws Exception {
        String path = "/api/questions/overview";
        publish("banking-v1", 200);
        publish("travel-v1", 200);
        assertEquals(401, send(null, path, null, true).statusCode());
        assertEquals(403, send("admin", path, null, true).statusCode());
        assertEquals(204, send("traveler", path, null, true).statusCode());
        for (String param : List.of("subjectId=102", "unitId=20", "role=EMPLOYEE", "tenantId=2")) {
            assertEquals(400, send("customer", path + "?" + param, null, true).statusCode());
        }

        var first = overview("customer");
        assertFalse(first.get("truncated").asBoolean());
        assertEquals("CUSTOMER", first.get("role").asString());
        var accounts = first.at("/reports/accounts");
        var loans = first.at("/reports/loans");
        assertEquals(3, accounts.size());
        assertEquals(4, loans.size());
        assertEquals("PRIMARY", accounts.get(0).get("holder").asString());
        assertEquals(45000, accounts.get(0).get("balance").asInt());
        assertEquals(4000, accounts.get(1).get("balance").asInt());
        assertEquals("CLOSED", accounts.get(2).get("status").asString());
        assertEquals(List.of(500000, 20000, 150000, 55000), principals(loans));
        assertTrue(
                loans.get(3).path("disbursed_on").isNull()
                        || loans.get(3).path("disbursed_on").isMissingNode());
        for (JsonNode account : accounts) {
            assertEquals(
                    Set.of("kind", "holder", "balance", "status", "balance_as_of"),
                    Set.copyOf(account.propertyNames()));
        }
        for (JsonNode loan : loans) {
            assertTrue(
                    Set.of("kind", "principal", "disbursed_on").containsAll(loan.propertyNames()));
        }
        var second = overview("customer2");
        assertEquals(2, second.at("/reports/accounts").size());
        assertEquals("JOINT", second.at("/reports/accounts/0/holder").asString());
        assertEquals(45000, second.at("/reports/accounts/0/balance").asInt());
        assertEquals(50000, second.at("/reports/accounts/1/balance").asInt());
        assertEquals(List.of(300000, 100000), principals(second.at("/reports/loans")));
        assertEquals(first, overview("customer"));

        var branch = overview("employee").get("reports");
        assertEquals(
                Set.of("issuedLoans", "loanPrincipal", "postedDeposits", "depositAmount"),
                Set.copyOf(branch.propertyNames()));
        assertEquals(6, branch.get("issuedLoans").asInt());
        assertEquals(1560000, branch.get("loanPrincipal").asInt());
        assertEquals(4, branch.get("postedDeposits").asInt());
        assertEquals(20750, branch.get("depositAmount").asInt());
        var other = overview("employee2").get("reports");
        assertEquals(1, other.get("issuedLoans").asInt());
        assertEquals(150000, other.get("loanPrincipal").asInt());
        assertEquals(1, other.get("postedDeposits").asInt());
        assertEquals(8000, other.get("depositAmount").asInt());

        publish("banking-v2", 1);
        assertEquals(5, overview("employee").at("/reports/issuedLoans").asInt());
        var limited = overview("customer");
        assertTrue(limited.get("truncated").asBoolean());
        assertEquals(1, limited.at("/reports/accounts").size());
        assertEquals(1, limited.at("/reports/loans").size());
    }

    private JsonNode overview(String user) throws Exception {
        var res = send(user, "/api/questions/overview", null, true);
        assertEquals(200, res.statusCode(), res.body());
        assertTrue(res.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        return json.readTree(res.body());
    }

    private List<Integer> principals(JsonNode loans) {
        var amounts = new ArrayList<Integer>();
        for (JsonNode loan : loans) amounts.add(loan.get("principal").asInt());
        return amounts;
    }

    private Set<String> names(JsonNode array) {
        var names = new HashSet<String>();
        for (var item : array) names.add(item.asString());
        return names;
    }

    private String normalized(JsonNode rows) {
        var out = new ArrayList<String>();
        for (var row : rows) {
            var cells = new ArrayList<String>();
            for (var cell : row)
                cells.add(
                        cell.isNumber()
                                ? cell.decimalValue().stripTrailingZeros().toPlainString()
                                : cell.asString());
            out.add(String.join("|", cells));
        }
        return String.join(";", out);
    }

    private void publish(String sample, int limit) throws Exception {
        ObjectNode doc =
                (ObjectNode) json.readTree(Files.readString(Path.of("samples", sample + ".json")));
        String id = doc.at("/domain/id").asString();
        var res = send("admin", "/api/domains/" + id, null, true);
        int next =
                res.statusCode() == 404 ? 1 : 1 + json.readTree(res.body()).get("version").asInt();
        doc.put("version", next);
        ((ObjectNode) doc.get("security")).put("maximumRows", limit);
        var uploaded = send("admin", "/api/domains", json.writeValueAsString(doc), true);
        assertEquals(201, uploaded.statusCode(), uploaded.body());
    }

    private JsonNode ask(String user, String domain, String question, int status) throws Exception {
        var res =
                send(
                        user,
                        "/api/questions",
                        json.writeValueAsString(Map.of("domainId", domain, "question", question)),
                        true);
        var body = json.readTree(res.body());
        assertEquals(status, res.statusCode(), question + " " + res.body());
        assertEquals(
                res.headers().firstValue("X-Request-Id").orElseThrow(),
                body.get("requestId").asString());
        return body;
    }

    private HttpResponse<String> send(String user, String path, String body, boolean header)
            throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (user != null)
            req.header(
                    "Authorization",
                    "Basic "
                            + Base64.getEncoder()
                                    .encodeToString((user + ":" + PWD).getBytes(UTF_8)));
        if (header) req.header("X-Requested-With", "XMLHttpRequest");
        if (body != null)
            req.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
        return http.send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> mcp(String user, String method, Object params) throws Exception {
        return send(user, "/api/mcp", json.writeValueAsString(Map.of(
                "jsonrpc", "2.0", "id", 7, "method", method, "params", params)), true);
    }

    @Test
    void externalReportToolRequiresAskAuthorityAndOffersOnlyOneTool() throws Exception {
        assertEquals(401, mcp(null, "tools/list", Map.of()).statusCode());
        assertEquals(403, mcp("admin", "tools/list", Map.of()).statusCode());
        assertEquals(403, send("employee", "/api/mcp", "{}", false).statusCode());
        var hello = mcp("employee", "initialize", Map.of("protocolVersion", "2025-06-18"));
        assertEquals("2025-06-18", json.readTree(hello.body()).at("/result/protocolVersion").asString());
        var tools = json.readTree(mcp("employee", "tools/list", Map.of()).body()).at("/result/tools");
        assertEquals(1, tools.size());
        assertEquals("buildAndRunReport", tools.at("/0/name").asString());
        assertFalse(tools.toString().contains("readApprovedCategories"));
    }

    @Test
    void externalReportNeverAcceptsSqlOrCallerScope() throws Exception {
        for (String key : List.of("sql", "role", "customerId", "tenant", "domainId", "parameters")) {
            var reply = mcp("employee", "tools/call", Map.of("name", "buildAndRunReport",
                    "arguments", Map.of("question", "Count records", key, "ignored")));
            assertEquals(-32602, json.readTree(reply.body()).at("/error/code").asInt(), reply.body());
        }
    }

    @Test
    void externalReportSupportsDirectIntentAndServerInterpretationAndRejectsStaleCatalog() throws Exception {
        publish("banking-v1", 200);
        var sample = json.readTree(Files.readString(Path.of("src/main/resources/recordings.json"))).get(0);
        var args = json.createObjectNode().put("question", sample.get("question").asString());
        var call = Map.of("name", "buildAndRunReport", "arguments", args);
        var response = json.readTree(mcp("employee", "tools/call", call).body());
        assertFalse(response.at("/result/isError").asBoolean(true), response.toString());
        var payload = json.readTree(response.at("/result/content/0/text").asString());
        assertEquals(4, payload.at("/result/rows/0/0").asInt());
        assertFalse(payload.has("sql") || payload.has("parameters"));
        args.set("intent", sample.get("intent"));
        args.set("catalogVersion", payload.get("catalogVersion"));
        var direct = json.readTree(mcp("employee", "tools/call", call).body());
        assertEquals(payload, json.readTree(direct.at("/result/content/0/text").asString()));
        args.put("catalogVersion", payload.get("catalogVersion").asInt() + 1);
        assertTrue(mcp("employee", "tools/call", call).body().contains("CATALOG_CHANGED"));
    }
}
