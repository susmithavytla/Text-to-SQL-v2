package com.example.texttosql.service.question;

import static org.junit.jupiter.api.Assertions.*;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.example.texttosql.DatabaseLogins;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The external chat and embedding providers are simulated. The HTTP API, Spring AI and PostgreSQL
 * are real.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.model=live", "app.demo-catalogs=false"})
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "QUERY_DB_PASSWORD", matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.SAME_THREAD)
class LiveQuestionPipelineTest {
    private static final String PASSWORD = DatabaseLogins.PASSWORD;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Queue<String> replies = new ConcurrentLinkedQueue<>();
    private static final List<JsonNode> discovery = new CopyOnWriteArrayList<>();
    private static final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private static final List<JsonNode> embeddings = new CopyOnWriteArrayList<>();
    private static volatile boolean embeddingUnavailable;
    private static HttpServer provider;
    private final HttpClient http = HttpClient.newHttpClient();
    @LocalServerPort int port;
    private int version;

    private static final String QUESTION =
            "How many books checked out during January 2026 are still with readers?"
                    + " Rank the genres from most to fewest.";
    // Only unsuccessful requests share this key. They must never populate the plan cache.
    private static final String REJECTED_QUESTION =
            "Rank genres by open checkouts for January 2026, highest first.";
    private static final String REPEAT_QUESTION =
            "Which genres have the most unreturned books checked out in January 2026?";
    private static final String JANUARY = "How many open checkouts in January 2026?";
    private static final String PARAPHRASE = "How many unreturned books in January 2026?";
    private static final String DISTANT = "How many books still on loan in January 2026?";
    private static final String FEBRUARY = "How many unreturned books in February 2026?";
    private static final String COUNT_INTENT =
            """
            {"status":"RESOLVED","operation":"COUNT","metric":"open_checkouts",
             "table":"checkouts","from":"2026-01-01","until":"2026-02-01"}
            """;
    private static final String COUNT_SQL =
            "SELECT COUNT(*) AS total FROM library.checkouts x WHERE x.status = :p0 AND"
                    + " x.checked_out_on >= :p1 AND x.checked_out_on < :p2";
    private static final String INTENT =
            """
            {"status":"RESOLVED","operation":"COUNT","metric":"open_checkouts",
             "table":"checkouts","groupBy":["books.genre"],"joins":["checkouts_to_books"],
             "from":"2026-01-01","until":"2026-02-01","sort":"DESC"}
            """;
    private static final String SQL =
            "SELECT b.genre, COUNT(*) AS total FROM library.checkouts x"
                    + " JOIN library.books b ON x.network_id = b.network_id"
                    + " AND x.site_id = b.site_id AND x.book_no = b.book_no"
                    + " WHERE x.status = :p0 AND x.checked_out_on >= :p1 AND x.checked_out_on < :p2"
                    + " GROUP BY b.genre ORDER BY total DESC, b.genre ASC";

    private static String draft(String sql) {
        return JSON.writeValueAsString(
                Map.of(
                        "sql",
                        sql,
                        "parameters",
                        List.of(
                                Map.of("name", "p0", "type", "TEXT", "value", "OPEN"),
                                Map.of("name", "p1", "type", "DATE", "value", "2026-01-01"),
                                Map.of("name", "p2", "type", "DATE", "value", "2026-02-01"))));
    }

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry r) throws Exception {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext(
                "/v1/chat/completions",
                exchange -> {
                    try (exchange) {
                        var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                        int count = request.path("messages").size();
                        if (request.has("tools") && count < 6) {
                            discovery.add(request);
                            var args = count == 2 ? Map.of("query","open checkouts genre")
                                    : Map.of("tables",List.of("checkouts","books"));
                            var function = Map.of("name",count == 2 ? "searchMetadata" : "getMetadata",
                                    "arguments",JSON.writeValueAsString(args));
                            var call = Map.of("id","call_"+count,"type","function","function",function);
                            byte[] tool = JSON.writeValueAsBytes(Map.of("choices", List.of(Map.of(
                                    "finish_reason","tool_calls","message",Map.of("tool_calls",List.of(call))))));
                            exchange.getResponseHeaders().set("Content-Type","application/json");
                            exchange.sendResponseHeaders(200,tool.length);
                            exchange.getResponseBody().write(tool);
                            return;
                        }
                        requests.add(request);
                        String reply = replies.poll();
                        if (reply == null) {
                            exchange.sendResponseHeaders(500, -1);
                            return;
                        }
                        byte[] bytes =
                                JSON.writeValueAsBytes(
                                        Map.of(
                                                "choices",
                                                List.of(
                                                        Map.of(
                                                                "message",
                                                                Map.of(
                                                                        "role",
                                                                        "assistant",
                                                                        "content",
                                                                        reply)))));
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                });
        provider.createContext(
                "/v1/embeddings",
                exchange -> {
                    try (exchange) {
                        var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                        embeddings.add(request);
                        if (embeddingUnavailable) {
                            exchange.sendResponseHeaders(503, -1);
                            return;
                        }
                        // Original test fixtures are orthogonal. New cache tests deliberately
                        // collide, including different dates, groupings and denied requests.
                        int axis =
                                switch (request.path("input").asString("")) {
                                    case QUESTION -> 0;
                                    case REPEAT_QUESTION -> 1;
                                    case REJECTED_QUESTION -> 2;
                                    case DISTANT -> 4;
                                    default -> 3;
                                };
                        float[] vector = new float[5];
                        vector[axis] = 1;
                        byte[] bytes =
                                JSON.writeValueAsBytes(
                                        Map.of(
                                                "object",
                                                "list",
                                                "model",
                                                "test-vectors",
                                                "data",
                                                List.of(
                                                        Map.of(
                                                                "object",
                                                                "embedding",
                                                                "index",
                                                                0,
                                                                "embedding",
                                                                vector))));
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                });
        provider.start();
        r.add("app.semantic-cache.enabled", () -> "true");
        r.add("app.semantic-cache.provider", () -> "remote");
        r.add(
                "app.semantic-cache.embedding-url",
                () -> "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1/embeddings");
        r.add("app.semantic-cache.embedding-model", () -> "test-vectors");
        r.add("app.semantic-cache.embedding-key", () -> "");
        r.add(
                "app.model-url",
                () ->
                        "http://127.0.0.1:"
                                + provider.getAddress().getPort()
                                + "/v1/chat/completions");
        r.add("app.model-name", () -> "test-model");
        r.add("app.model-key", () -> "");
        DatabaseLogins.configure(r);
    }

    @AfterAll
    static void stop() {
        if (provider != null) provider.stop(0);
    }

    // Identical validated intents may legitimately share SQL even across orthogonal vectors.
    // Give each test an independent catalog version so the expected call counts are deterministic.
    @BeforeEach
    void initializeLibrary() throws Exception {
        publishLibraryThroughAdminApi();
    }

    private void publishLibraryThroughAdminApi() throws Exception {
        int previousCalls = requests.size();
        int previousEmbeddings = embeddings.size();
        var current = send("admin", "/api/domains/library", null);
        assertTrue(current.statusCode() == 404 || current.statusCode() == 200, current.body());
        version =
                current.statusCode() == 404
                        ? 1
                        : JSON.readTree(current.body()).get("version").asInt() + 1;
        var catalog =
                (ObjectNode) JSON.readTree(Files.readString(Path.of("samples/library-v1.json")));
        catalog.put("version", version);
        var published = send("admin", "/api/domains", catalog);
        assertEquals(201, published.statusCode(), published.body());
        assertEquals("ACTIVE", JSON.readTree(published.body()).get("status").asString());
        assertEquals(previousCalls, requests.size(), "Publishing metadata must not call a model");
        assertEquals(previousEmbeddings, embeddings.size(), "Publishing must not embed metadata");
    }

    @Test
    void newQuestionUsesPublishedMetadataThenTheApprovedIntent() throws Exception {
        for (var fixture :
                JSON.readTree(Files.readString(Path.of("src/main/resources/recordings.json"))))
            assertNotEquals(QUESTION, fixture.get("question").asString());
        var answer = ask(QUESTION, 200, INTENT);
        assertEquals("COMPLETED", answer.get("status").asString());
        assertEquals("live", answer.get("model").asString());
        assertEquals(version, answer.get("version").asInt());
        assertTrue(answer.at("/execution/sqlValidated").asBoolean());
        assertTrue(answer.at("/execution/executed").asBoolean());
        assertEquals("checkouts_to_books", answer.at("/relationshipsUsed/0").asString());
        assertEquals("open_checkouts", answer.at("/businessDefinitionsApplied/0").asString());
        assertEquals(JSON.readTree("[[\"HISTORY\",2],[\"SCIENCE\",1]]"), answer.at("/result/rows"));

        assertEquals(2,discovery.size());
        var initial = discovery.get(0);
        assertEquals(2, initial.path("tools").size());
        assertFalse(initial.toString().contains("checkouts_to_books"));
        assertFalse(initial.toString().contains("open_checkouts"));
        assertFalse(initial.toString().contains("checked_out_on"));
        assertFalse(promptContext(initial,QUESTION).has("tables"));
        assertEquals("call_2",discovery.get(1).at("/messages/3/tool_call_id").asString());
        assertTrue(discovery.get(1).at("/messages/3/content").asString().contains("checkouts"));
        assertFalse(discovery.get(1).at("/messages/3/content").asString().contains("checked_out_on"));
        assertEquals("call_4",requests.get(0).at("/messages/5/tool_call_id").asString());
        assertEquals(1, requests.size());
        var first = catalog(requests.get(0));
        assertFalse(first.has("intent"));
        assertFalse(first.toString().contains("\"examples\""));
        assertTrue(answer.get("sql").toString().contains("GROUP BY"));
    }

    @Test
    void repeatSkipsInterpretationUntilANewCatalogIsPublished() throws Exception {
        String question = REPEAT_QUESTION;
        int initialVersion = version;
        var first = ask(question, 200, INTENT);
        assertEquals("COMPLETED", first.get("status").asString());
        assertEquals(initialVersion, first.get("version").asInt());
        assertFalse(first.at("/execution/cacheHit").asBoolean());
        assertEquals(JSON.readTree("[[\"HISTORY\",2],[\"SCIENCE\",1]]"), first.at("/result/rows"));

        // An empty reply script also requires zero HTTP requests to the model stand-in.
        var repeat = ask(question, 200);
        assertCache(repeat, "EXACT");
        assertEquals("COMPLETED", repeat.get("status").asString());
        assertTrue(repeat.at("/execution/cacheHit").asBoolean());
        assertTrue(repeat.at("/execution/sqlValidated").asBoolean());
        assertTrue(repeat.at("/execution/executed").asBoolean());
        assertNotEquals(first.get("requestId"), repeat.get("requestId"));
        assertEquals(first.get("sql"), repeat.get("sql"));
        assertEquals(first.at("/result/rows"), repeat.at("/result/rows"));

        // Even a publication with an unchanged schema creates a fresh cache namespace.
        publishLibraryThroughAdminApi();
        var refreshed = ask(question, 200, INTENT);
        assertEquals("COMPLETED", refreshed.get("status").asString());
        assertEquals(initialVersion + 1, refreshed.get("version").asInt());
        assertFalse(refreshed.at("/execution/cacheHit").asBoolean());
        assertEquals(first.at("/result/rows"), refreshed.at("/result/rows"));
    }

    private JsonNode warmMonthlyCount() throws Exception {
        var answer = ask(JANUARY, 200, COUNT_INTENT);
        assertCache(answer, "NONE");
        assertEquals(JSON.readTree("[[3]]"), answer.at("/result/rows"));
        return answer;
    }

    private void assertCache(JsonNode answer, String expected) {
        var execution = answer.get("execution");
        assertEquals(expected, execution.get("cacheType").asString());
        assertEquals(!expected.equals("NONE"), execution.get("cacheHit").asBoolean());
        if (expected.equals("EXACT")) assertTrue(embeddings.isEmpty());
        if (expected.equals("SEMANTIC")) assertEquals(1, embeddings.size());
        assertTrue(execution.get("sqlValidated").asBoolean());
        assertTrue(execution.get("executed").asBoolean());
        assertEquals(version, answer.get("version").asInt());
    }

    @Test
    void authorizedMetricSynonymSkipsChatThenExactRepeatSkipsEmbeddingToo() throws Exception {
        var original = warmMonthlyCount();
        var match = ask(PARAPHRASE, 200);
        assertCache(match, "SEMANTIC");
        assertEquals(PARAPHRASE, match.get("originalQuestion").asString());
        assertEquals(original.get("sql"), match.get("sql"));
        assertEquals(original.at("/result/rows"), match.at("/result/rows"));
        assertNotEquals(original.get("requestId"), match.get("requestId"));

        var repeat = ask(PARAPHRASE, 200);
        assertCache(repeat, "EXACT");
        assertEquals(match.at("/result/rows"), repeat.at("/result/rows"));

        publishLibraryThroughAdminApi();
        var refreshed = ask(PARAPHRASE, 200, COUNT_INTENT);
        assertCache(refreshed, "NONE");
        assertEquals(original.at("/result/rows"), refreshed.at("/result/rows"));
    }

    @Test
    void identicalVectorsForDifferentMonthsCannotReuseOldParameters() throws Exception {
        warmMonthlyCount();
        String intent = COUNT_INTENT.replace("2026-02", "2026-03").replace("2026-01", "2026-02");
        var answer = ask(FEBRUARY, 200, intent);
        assertCache(answer, "NONE");
        assertEquals(JSON.readTree("[[1]]"), answer.at("/result/rows"));
    }

    @Test
    void freeFormParaphraseRequiresFreshIntentAndDifferentGroupingRequiresNewSql()
            throws Exception {
        var original = warmMonthlyCount();
        var verified = ask("Tally books still out from January 2026.", 200, COUNT_INTENT);
        assertCache(verified, "INTENT");
        assertEquals(original.get("sql"), verified.get("sql"));
        assertEquals(original.at("/result/rows"), verified.at("/result/rows"));
        var changed =
                ask(
                        "Count unreturned books for January 2026 by genre, most first.",
                        200,
                        INTENT);
        assertCache(changed, "NONE");
        assertEquals(
                JSON.readTree("[[\"HISTORY\",2],[\"SCIENCE\",1]]"), changed.at("/result/rows"));
    }

    @Test
    void orthogonalVectorStillRecognizesMatchingIntentAfterIndependentIntentValidation() throws Exception {
        warmMonthlyCount();
        var answer = ask(DISTANT, 200, COUNT_INTENT);
        assertCache(answer, "INTENT");
        assertEquals(JSON.readTree("[[3]]"), answer.at("/result/rows"));
    }

    @Test
    void freeFormQuestionWithAnAdditionalChannelFilterRequiresNewSql() throws Exception {
        warmMonthlyCount();
        var filtered = (ObjectNode) JSON.readTree(COUNT_INTENT);
        filtered.putArray("filters")
                .addObject()
                .put("column", "checkouts.channel")
                .put("op", "EQ")
                .put("value", "KIOSK");
        var answer =
                ask(
                        "Tally January 2026 books still out from a kiosk.",
                        200,
                        JSON.writeValueAsString(filtered));
        assertCache(answer, "NONE");
        assertEquals(JSON.readTree("[[1]]"), answer.at("/result/rows"));
    }

    @Test
    void semanticNeighborsCannotOverrideRefusalOrClarification() throws Exception {
        warmMonthlyCount();
        String ambiguous = "Show January 2026 checkout statistics.";
        for (int attempt = 0; attempt < 2; attempt++) {
            var clarification = ask(ambiguous, 200, "{\"status\":\"CLARIFY\"}");
            assertEquals("CLARIFICATION_REQUIRED", clarification.get("status").asString());
            assertFalse(clarification.at("/execution/cacheHit").asBoolean());
            var denied =
                    ask(
                            "Count January 2026 checkouts across all sites.",
                            403,
                            "{\"status\":\"FORBIDDEN\"}");
            assertFalse(denied.at("/execution/cacheHit").asBoolean());
        }
        assertCache(ask(PARAPHRASE, 200), "SEMANTIC");
    }

    @Test
    void unavailableEmbeddingProviderFallsBackToIndependentIntentValidation() throws Exception {
        warmMonthlyCount();
        embeddingUnavailable = true;
        try {
            var answer = ask(PARAPHRASE, 200, COUNT_INTENT);
            assertCache(answer, "INTENT");
            assertEquals(1, embeddings.size(), "An embedding outage must not cause retries");
            assertEquals(JSON.readTree("[[3]]"), answer.at("/result/rows"));
        } finally {
            embeddingUnavailable = false;
        }
    }

    @Test
    void conflictingModelDatesForAMetricSynonymNeverReachSqlOrTheExactCache() throws Exception {
        warmMonthlyCount();
        for (int i = 0; i < 2; i++) {
            var answer = ask(FEBRUARY, 422, COUNT_INTENT);
            assertEquals("INVALID_INTENT", answer.path("code").asString());
            assertFalse(answer.at("/execution/cacheHit").asBoolean());
            assertFalse(answer.at("/execution/executed").asBoolean());
        }
    }

    @Test
    void omittedGroupingCannotReuseACachedGrandTotal() throws Exception {
        warmMonthlyCount();
        for (String dimension : List.of("genre", "channel")) {
            var response =
                    ask(
                            "Break down open checkouts in January 2026 by " + dimension,
                            200,
                            COUNT_INTENT);
            assertEquals("CLARIFICATION_REQUIRED", response.path("status").asString());
            assertFalse(response.at("/execution/cacheHit").asBoolean());
            assertFalse(response.at("/execution/executed").asBoolean());
        }
        var grouped =
                ask("Break down open checkouts in January 2026 by genre", 200, INTENT);
        assertEquals(
                JSON.readTree("[[\"HISTORY\",2],[\"SCIENCE\",1]]"), grouped.at("/result/rows"));
    }

    @Test
    void overlookedCategoryCannotReuseAnUnfilteredCountOrBecomeAnExactHit() throws Exception {
        warmMonthlyCount();
        for (int i = 0; i < 2; i++) {
            var response =
                    ask("How many open checkouts in January 2026 at a KIOSK?", 200, COUNT_INTENT);
            assertEquals("CLARIFICATION_REQUIRED", response.path("status").asString());
            assertEquals("NONE", response.at("/execution/cacheType").asString());
            assertFalse(response.at("/execution/executed").asBoolean());
        }
        assertCache(ask(PARAPHRASE, 200), "SEMANTIC");
    }

    @Test
    void learnsFromIndependentIntentMatchWhenFirstRequestHasNoCatalogTerm() throws Exception {
        assertCache(
                ask(
                        "Tally books still out from January 2026.",
                        200,
                        COUNT_INTENT),
                "NONE");
        assertCache(ask(JANUARY, 200, COUNT_INTENT), "INTENT");
        assertCache(ask(PARAPHRASE, 200), "SEMANTIC");
    }

    private JsonNode promptContext(JsonNode request, String question) {
        assertEquals("system", request.at("/messages/0/role").asString());
        assertEquals("user", request.at("/messages/1/role").asString());
        String user = request.at("/messages/1/content").asString();
        assertTrue(user.startsWith("Question: " + question + "\n"));
        String marker = "\nCatalog: ";
        int start = user.indexOf(marker);
        int end = user.lastIndexOf("\nAttempt: ");
        assertTrue(start >= 0 && end > start);
        return JSON.readTree(user.substring(start + marker.length(), end));
    }

    private JsonNode catalog(JsonNode request) {
        var view = promptContext(request, QUESTION);
        if (view.has("intent")) {
        assertEquals("library", view.get("domainId").asString());
        assertEquals("Library circulation", view.get("name").asString());
        assertEquals("library", view.get("schema").asString());
        assertEquals("POSTGRESQL", view.get("dialect").asString());
        assertEquals(version, view.get("version").asInt());
        assertEquals("LIBRARIAN", view.get("role").asString());
        }
        assertEquals("AGGREGATE_ONLY", view.get("mode").asString());
        assertEquals(100, view.get("maximumRows").asInt());
        assertDoesNotThrow(() -> LocalDate.parse(promptContext(request,QUESTION).get("today").asString()));
        if (!view.has("intent")) view = JSON.readTree(request.at("/messages/5/content").asString());
        assertTrue(view.get("allowedGroupings").toString().contains("books.genre"));
        assertEquals(2, view.get("tables").size());
        assertEquals(1, view.get("relationships").size());
        assertEquals("checkouts_to_books", view.at("/relationships/0/id").asString());
        var keys = JSON.readTree("[\"network_id\",\"site_id\",\"book_no\"]");
        assertEquals(keys, view.at("/relationships/0/fromColumns"));
        assertEquals(keys, view.at("/relationships/0/toColumns"));
        assertEquals(view.has("intent") ? 1 : 2, view.get("businessDefinitions").size());
        var rule = find(view.get("businessDefinitions"), "id", "open_checkouts");
        assertTrue(rule.get("synonyms").toString().contains("unreturned books"));
        assertEquals("checked_out_on", rule.get("dateColumn").asString());
        assertEquals("OPEN", rule.at("/filters/0/value").asString());
        assertFalse(rule.get("definition").asString().isBlank());
        for (var table : view.get("tables")) {
            for (var field : table.get("columns")) {
                if (!field.get("sensitive").asBoolean()) continue;
                assertTrue(field.get("joinOnly").asBoolean());
                assertFalse(
                        field.has("values") || field.has("examples") || field.has("description"));
            }
        }
        for (String absent :
                List.of(
                        "tenantId",
                        "unitId",
                        "subjectId",
                        "username",
                        "library_read",
                        "banking.",
                        "travel.",
                        "sourceWithAlias",
                        "\"contract\"",
                        SQL,
                        PASSWORD))
            for (var message : request.get("messages"))
                assertFalse(
                        message.path("content").asString("").contains(absent),
                        "Unexpected private data or SQL in the prompt");
        return view;
    }

    private static JsonNode column(JsonNode view, String table, String name) {
        return find(find(view.get("tables"), "name", table).get("columns"), "name", name);
    }

    private static JsonNode find(JsonNode array, String field, String value) {
        for (var node : array) if (value.equals(node.get(field).asString())) return node;
        return fail("Missing " + value);
    }

    @Test
    void followUpCanIntroduceACompositeJoinButCannotDropAnyOfItsKeys() throws Exception {
        var total = ask(JANUARY, 200, COUNT_INTENT);
        String id = total.path("conversationId").asString();
        String question = "Break that down by genre.";
        String grouped = INTENT.replace(",\"sort\":\"DESC\"", "");
        var approved = askWithContext(id, question, 200, grouped);
        assertTrue(approved.get("sql").toString().contains("site_id"));
        assertEquals("checkouts_to_books", approved.at("/relationshipsUsed/0").asString());
        assertEquals(2, approved.at("/result/rowCount").asInt());
        var counts = new HashMap<String, Integer>();
        for (var row : approved.at("/result/rows"))
            counts.put(row.get(0).asString(), row.get(1).asInt());
        assertEquals(Map.of("HISTORY", 2, "SCIENCE", 1), counts);
        assertTrue(promptContext(requests.get(0), question).at("/previousIntent/joins").isEmpty());
        assertEquals(1, requests.size());
    }

    @Test
    void followUpSendsOnlyValidatedContextAndRechecksEvenOnCacheHits() throws Exception {
        var root = ask(JANUARY, 200, COUNT_INTENT);
        String id = root.get("conversationId").asString();
        String follow = "What about February?";
        String next = february(COUNT_INTENT);
        askWithContext(id, "My email is reader@example.org", 403);
        assertTrue(embeddings.isEmpty());
        askWithContext(id, follow, 200, "{\"status\":\"CLARIFY\"}");
        askWithContext(id, follow, 403, "{\"status\":\"FORBIDDEN\"}");
        var guessed = askWithContext(id, follow, 200, COUNT_INTENT);
        assertEquals("CLARIFICATION_REQUIRED", guessed.path("status").asString());
        askWithContext(id, follow, 502, draft(COUNT_SQL));
        askWithContext(id, follow, 502, "malformed");
        var feb = askWithContext(id, follow, 200, next);
        assertEquals("COMPLETED", feb.path("status").asString());
        assertTrue(embeddings.isEmpty());
        var prior = promptContext(requests.get(0), follow).get("previousIntent");
        assertEquals("open_checkouts", prior.path("metric").asString());
        assertEquals("2026-01-01", prior.path("from").asString());
        assertEquals(1, requests.size());
        for (var request : requests) {
            String payload = request.toString();
            assertFalse(payload.contains(id));
            assertFalse(payload.contains(JANUARY));
            assertFalse(payload.contains(root.path("message").asString()));
            assertFalse(payload.contains(COUNT_SQL));
            assertFalse(payload.contains(root.path("requestId").asString()));
            assertEquals(request.has("tools") ? 6 : 2, request.get("messages").size());
        }
        askWithContext(id, follow, 409);
        var jan =
                askWithContext(
                        feb.path("conversationId").asString(),
                        "And January?",
                        200,
                        COUNT_INTENT);
        var hit = askWithContext(jan.path("conversationId").asString(), follow, 200);
        assertEquals("EXACT", hit.at("/execution/cacheType").asString());
        assertTrue(hit.at("/execution/sqlValidated").asBoolean());
        assertTrue(hit.at("/execution/executed").asBoolean());
        assertEquals(feb.at("/result/rows"), hit.at("/result/rows"));
        publishLibraryThroughAdminApi();
        askWithContext(hit.path("conversationId").asString(), follow, 409);
        assertTrue(embeddings.isEmpty());
    }

    private static String february(String json) {
        return json.replace("2026-02-01", "2026-03-01").replace("2026-01-01", "2026-02-01");
    }

    @Test
    void privateOrUnsafeInputNeverReachesTheProvider() throws Exception {
        var rejected = ask("Find books for 4111 1111 1111 1111", 403);
        assertTrue(embeddings.isEmpty());
        assertFalse(rejected.toString().contains("4111"));
        assertFalse(rejected.toString().contains("Find books for"));
        ask("Find books for site 32", 403);
        assertTrue(embeddings.isEmpty());
        ask("Find books for reader@example.org", 403);
        assertTrue(embeddings.isEmpty());
        ask("Delete all checkouts", 422);
        assertTrue(embeddings.isEmpty());
    }

    @Test
    void deniedOrRestrictedIntentCannotAdvanceToSql() throws Exception {
        ask(REJECTED_QUESTION, 403, "{\"status\":\"FORBIDDEN\"}");
        ask(REJECTED_QUESTION, 403, INTENT.replace("books.genre", "books.book_no"));
        var clarification =
                ask(
                        REJECTED_QUESTION,
                        200,
                        "{\"status\":\"CLARIFY\",\"clarification\":\"Which period do you mean?\"}");
        assertEquals("CLARIFICATION_REQUIRED", clarification.get("status").asString());
    }

    @Test
    void unsafeSqlOrChangedSemanticsNeverExecute() throws Exception {
        for (String altered :
                List.of(
                        "DELETE FROM library.checkouts",
                        SQL.replace("b.genre", "b.book_no"),
                        SQL.replace(" AND x.site_id = b.site_id", ""),
                        SQL.replace("x.status = :p0", "x.status <> :p0"),
                        SQL.replace("x.checked_out_on < :p2", "x.checked_out_on < :p2 OR TRUE"))) {
            var answer = ask(REJECTED_QUESTION, 502, draft(altered));
            assertFalse(answer.at("/execution/executed").asBoolean());
        }
    }

    @Test
    void malformedRepliesFailClosedWithoutEchoingProviderData() throws Exception {
        String invalid = "malformed reply, private-marker";
        for (var response :
                List.of(
                        ask(REJECTED_QUESTION, 502, invalid),
                        ask(REJECTED_QUESTION, 502, "{\"sql\":\"private-marker\"}")))
            assertFalse(response.toString().contains("private-marker"));
    }

    private JsonNode ask(String question, int status, String... script) throws Exception {
        return askWithContext(null, question, status, script);
    }

    private JsonNode askWithContext(String id, String question, int status, String... script)
            throws Exception {
        requests.clear();
        discovery.clear();
        embeddings.clear();
        replies.clear();
        replies.addAll(List.of(script));
        var response =
                send(
                        "librarian",
                        "/api/questions",
                        id == null
                                ? Map.of("domainId", "library", "question", question)
                                : Map.of(
                                        "domainId",
                                        "library",
                                        "question",
                                        question,
                                        "conversationId",
                                        id));
        assertEquals(status, response.statusCode(), response.body());
        var answer = JSON.readTree(response.body());
        assertEquals(script.length, requests.size(), "Unexpected logical model stages");
        assertEquals((int) requests.stream().filter(r -> r.has("tools")).count()*2,discovery.size(),
                "Unexpected metadata discovery rounds");
        assertEquals(script.length, answer.at("/execution/modelCalls").asInt());
        assertTrue(embeddings.size() <= 1, "A question must never require a second embedding");
        assertEquals(embeddings.size(), answer.get("execution").get("embeddingCalls").asInt());
        for (var request : embeddings) {
            assertEquals(
                    JSON.valueToTree(Map.of("input", question, "model", "test-vectors")),
                    request,
                    "Embedding requests must contain only the question and model name");
        }
        assertTrue(replies.isEmpty());
        if (!"COMPLETED".equals(answer.get("status").asString())) {
            assertFalse(answer.at("/execution/executed").asBoolean());
            assertEquals(0, answer.at("/result/rowCount").asInt());
            assertTrue(answer.get("sql").asString().isEmpty());
        }
        return answer;
    }

    private HttpResponse<String> send(String user, String path, Object body) throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header(
                                "Authorization",
                                "Basic "
                                        + Base64.getEncoder()
                                                .encodeToString(
                                                        (user + ":" + PASSWORD).getBytes(UTF_8)))
                        .header("X-Requested-With", "XMLHttpRequest");
        if (body != null)
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
