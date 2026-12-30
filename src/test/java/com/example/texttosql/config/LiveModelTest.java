package com.example.texttosql.config;

import static org.junit.jupiter.api.Assertions.*;

import com.example.texttosql.ai.IntentModel;
import com.example.texttosql.dto.ai.DraftInput;
import com.example.texttosql.dto.ai.SqlCandidate;
import com.example.texttosql.exception.ModelNotConfiguredException;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises the full ChatClient and JSON transport, using only a disposable loopback server. */
@ExtendWith(OutputCaptureExtension.class)
class LiveModelTest {
    private static final DraftInput INPUT =
            new DraftInput(
                    "How many confirmed bookings?",
                    "{\"domainId\":\"travel\",\"table\":\"travel.bookings\",\"version\":1}",
                    DraftInput.Attempt.INITIAL);
    private static final String SECRET = "local-only-test-token";
    private static final String PRIVATE = "do-not-log-this-provider-response";
    private static final String PATH = "/v1/chat/completions";
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<String> auth = new AtomicReference<>();
    private final AtomicReference<String> body = new AtomicReference<>();
    private HttpServer server;
    private String endpoint;
    private volatile int status = 200;
    private volatile int firstStatus = 200;
    private volatile boolean disconnectFirst;
    private volatile boolean stall;
    private final List<Long> times = new CopyOnWriteArrayList<>();
    private volatile String reply = "";
    private volatile boolean requestItems;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + PATH;
        server.createContext(
                PATH,
                exchange -> {
                    try (exchange) {
                        int attempt = calls.incrementAndGet();
                        times.add(System.nanoTime());
                        auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                        body.set(
                                new String(
                                        exchange.getRequestBody().readAllBytes(),
                                        StandardCharsets.UTF_8));
                        if (disconnectFirst && attempt == 1) return;
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        if (status == 307)
                            exchange.getResponseHeaders().set("Location", endpoint + "/redirect");
                        String output = reply;
                        if (requestItems && attempt == 1) {
                            var function = Map.of("name","getMetadata","arguments","{\"tables\":[\"items\"]}");
                            var call = Map.of("id","inventory_call","type","function","function",function);
                            output = mapper.writeValueAsString(Map.of("choices",List.of(Map.of(
                                    "finish_reason","tool_calls","message",Map.of("tool_calls",List.of(call))))));
                        }
                        byte[] bytes = output.getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(
                                firstStatus != 200 && attempt == 1 ? firstStatus : status,
                                0); // Chunked, so the byte limit must work without Content-Length.
                        if (stall) {
                            exchange.getResponseBody().flush();
                            try {
                                TimeUnit.MILLISECONDS.sleep(600);
                            } catch (InterruptedException ex) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        exchange.getResponseBody().write(bytes);
                    }
                });
        server.start();
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private String completion(String content) {
        return mapper.writeValueAsString(
                Map.of(
                        "choices",
                        List.of(
                                Map.of(
                                        "finish_reason",
                                        "stop",
                                        "message",
                                        Map.of("role", "assistant", "content", content)))));
    }

    private ChatModel transport(String url, String key) {
        var config = new LiveModelConfig();
        return config.liveChatModel(
                mapper, url, "demo", key, 1500, config.llmCircuitBreaker(1, 60, 2));
    }

    private IntentModel intentFor(org.springframework.ai.chat.model.ChatModel transport) {
        return new LiveModelConfig().liveIntentModel(transport, new com.example.texttosql.mcp.MetadataMcp());
    }

    private IntentModel live() {
        return intentFor(transport(endpoint, SECRET));
    }

    @Test
    void liveIntentBeanSendsOnlyThePromptAndProviderOptions(CapturedOutput output) {
        var expected = mapper.readValue("{\"status\":\"UNSUPPORTED\"}", com.example.texttosql.dto.ai.QueryIntent.class);
        reply = completion(mapper.writeValueAsString(expected));
        var context =
                new ApplicationContextRunner()
                        .withUserConfiguration(LiveModelConfig.class)
                        .withBean(JsonMapper.class, () -> mapper);
        context.withPropertyValues("app.model=offline")
                .run(
                        c -> {
                            assertTrue(c.getBeansOfType(IntentModel.class).isEmpty());
                        });
        context.withPropertyValues(
                        "app.model=live",
                        "app.model-name=demo-model",
                        "app.model-url=" + endpoint,
                        "app.model-key=" + SECRET)
                .run(c -> assertEquals(expected, c.getBean(IntentModel.class).interpret(INPUT)));
        assertEquals(1, calls.get());
        assertEquals("Bearer " + SECRET, auth.get());
        var sent = mapper.readTree(body.get());
        assertEquals("demo-model", sent.path("model").asString());
        assertEquals(2048, sent.path("max_completion_tokens").asInt());
        assertEquals("json_object", sent.at("/response_format/type").asString());
        assertTrue(sent.at("/messages/0/content").asString().contains("Never output SQL"));
        assertTrue(sent.at("/messages/1/content").asString().contains(INPUT.question()));
        assertFalse(sent.at("/messages/1/content").asString().contains("travel.bookings"));
        assertEquals(2, sent.path("tools").size());
        assertFalse(body.get().contains(SECRET));
        assertFalse(output.getAll().contains(SECRET));
    }

    @Test
    void metadataDiscoveryAndInterpretationUseOnlyTheProvidedContext() {
        requestItems = true;
        var intentInput =
                new DraftInput(
                        "Count active items in May 2031",
                        """
{"today":"2031-06-03","domainId":"inventory","schema":"catalog_v4",
 "businessDefinitions":[{"id":"enabled_items","table":"items"}],
 "tables":[{"name":"items","columns":[{"name":"state","values":["ACTIVE"]}]}]}
""",
                        DraftInput.Attempt.INITIAL);
        var context =
                new ApplicationContextRunner()
                        .withUserConfiguration(LiveModelConfig.class)
                        .withBean(JsonMapper.class, () -> mapper)
                        .withPropertyValues(
                                "app.model=live",
                                "app.model-url=" + endpoint,
                                "app.model-name=demo-model",
                                "app.model-key=" + SECRET);
        context.run(
                c -> {
                    assertEquals(0, calls.get());
                    reply =
                            completion(
                                    """
{"status":"RESOLVED","operation":"COUNT","metric":"enabled_items",
 "table":"items","from":"2031-05-01","until":"2031-06-01",
 "filters":[{"column":"items.state","op":"EQ","value":"ACTIVE"}]}
""");
                    var intent = c.getBean(IntentModel.class).interpret(intentInput);
                    assertEquals("COUNT", intent.operation());
                    assertEquals("2031-05-01", intent.from().toString());
                    assertEquals("ACTIVE", intent.filters().get(0).value());
                    assertEquals(List.of(), intent.fields());
                    assertEquals(List.of(), intent.groupBy());
                    assertEquals(List.of(), intent.joins());
                    assertThrows(
                            UnsupportedOperationException.class, () -> intent.filters().clear());
                    var first = mapper.readTree(body.get());
                    assertTrue(first.at("/messages/0/content").asString().contains("Interpret"));
                    assertFalse(first.at("/messages/1/content").asString().contains("items.state"));
                    assertFalse(first.at("/messages/1/content").asString().contains("catalog_v4"));
                    assertEquals("tool",first.at("/messages/3/role").asString());
                    assertTrue(first.at("/messages/3/content").asString().contains("ACTIVE"));
                    assertEquals(2,first.path("tools").size());
                    assertTrue(
                            first.at("/messages/1/content").asString().contains("clarification"));
                    assertFalse(body.get().contains(SECRET));
                    assertEquals(2, calls.get());
                });
    }

    @Test
    void unconfiguredLiveModeLetsAdminStartButCannotAnswerQuestions() {
        new ApplicationContextRunner()
                .withUserConfiguration(LiveModelConfig.class)
                .withBean(JsonMapper.class, () -> mapper)
                .withPropertyValues("app.model=live")
                .run(
                        c -> {
                            assertThrows(
                                    ModelNotConfiguredException.class,
                                    () -> c.getBean(IntentModel.class).interpret(INPUT));

                        });
        assertEquals(0, calls.get());
    }

    @Test
    void intentParsingRejectsCoercionDuplicatesExtraFieldsAndTruncatedJson(CapturedOutput output) {
        var intentModel = new LiveModelConfig().liveIntentModel(transport(endpoint, SECRET),new com.example.texttosql.mcp.MetadataMcp());
        for (String invalid :
                List.of(
                        "{}",
                        "null",
                        "{\"status\":7}",
                        "{\"status\":\"RESOLVED\",\"status\":\"UNSAFE\"}",
                        "{\"status\":\"CLARIFY\",\"from\":[2030,1,1]}",
                        "{\"status\":\"CLARIFY\",\"limit\":1.1}",
                        "{\"status\":\"CLARIFY\",\"limit\":\"5\"}",
                        "{\"status\":\"UNSUPPORTED\",\"sql\":\"" + PRIVATE + "\"}",
                        "{\"status\":\"UNSAFE\"} {}",
                        PRIVATE)) {
            reply = completion(invalid);
            var failure =
                    assertThrows(IllegalStateException.class, () -> intentModel.interpret(INPUT));
            assertFalse(failure.toString().contains(PRIVATE));
        }
        reply = completion("{\"status\":\"CLARIFY\",\"clarification\":\"Which period?\"}");
        assertEquals("Which period?", intentModel.interpret(INPUT).clarification());
        assertFalse(output.getAll().contains(SECRET));
        assertFalse(output.getAll().contains(PRIVATE));
    }

    @Test
    void localModelMayRunWithoutAKey() {
        reply = completion("{\"status\":\"UNSUPPORTED\"}");
        intentFor(transport(endpoint, "")).interpret(INPUT);
        assertNull(auth.get());
    }

    @Test
    void permanentErrorsAndRedirectsAreNeverRetriedOrEchoed(CapturedOutput output) {
        var model = live();
        reply = PRIVATE;
        for (int code : List.of(307, 400, 401, 403)) {
            status = code;
            var failure = assertThrows(IllegalStateException.class, () -> model.interpret(INPUT));
            assertFalse(failure.toString().contains(PRIVATE));
        }
        assertEquals(4, calls.get());
        assertFalse(output.getAll().contains(PRIVATE));
        assertFalse(output.getAll().contains(SECRET));
    }

    @ParameterizedTest
    @ValueSource(ints = {408, 429, 500, 502, 503, 504})
    void temporaryOutageRetriesAfterTheConfiguredInterval(int code) {
        firstStatus = code;
        reply = completion("{\"status\":\"UNSUPPORTED\"}");
        assertEquals("UNSUPPORTED", live().interpret(INPUT).status());
        assertEquals(2, calls.get());
        assertTrue(times.get(1) - times.get(0) >= TimeUnit.MILLISECONDS.toNanos(55));
    }

    @Test
    void droppedConnectionRetriesTheSamePrompt() {
        disconnectFirst = true;
        reply = completion("{\"status\":\"UNSUPPORTED\"}");
        assertEquals("UNSUPPORTED", live().interpret(INPUT).status());
        assertEquals(2, calls.get());
    }

    @Test
    void intentAndDraftShareOneSpringCircuitAndRecoverAfterTheCooldown(CapturedOutput output) {
        new ApplicationContextRunner()
                .withUserConfiguration(LiveModelConfig.class)
                .withBean(JsonMapper.class, () -> mapper)
                .withPropertyValues(
                        "app.model-url=" + endpoint,
                        "app.model-name=demo",
                        "app.resilience.timeout-ms=1500",
                        "app.resilience.max-retries=1",
                        "app.resilience.retry-delay-ms=20",
                        "app.resilience.open-seconds=1")
                .run(
                        c -> {
                            var intent = c.getBean(IntentModel.class);
                            var sql = c.getBean(IntentModel.class);
                            status = 503;
                            reply = PRIVATE;
                            assertThrows(
                                    IllegalStateException.class, () -> intent.interpret(INPUT));
                            assertEquals(2, calls.get());
                            status = 200;
                            reply = completion("{\"status\":\"UNSUPPORTED\"}");
                            assertThrows(IllegalStateException.class, () -> sql.interpret(INPUT));
                            assertEquals(2, calls.get(), "Open circuit must not contact the LLM");
                            TimeUnit.MILLISECONDS.sleep(1100);
                            assertEquals("UNSUPPORTED", sql.interpret(INPUT).status());
                            assertEquals("UNSUPPORTED", sql.interpret(INPUT).status());
                            assertEquals(4, calls.get());
                            assertFalse(output.getAll().contains(PRIVATE));
                        });
    }

    @Test
    void timeoutBoundsTheResponseBodyAndOpensTheCircuitEvenWithRetriesDisabled() {
        var config = new LiveModelConfig();
        var model =
                intentFor(
                        config.liveChatModel(
                                mapper,
                                endpoint,
                                "demo",
                                SECRET,
                                150,
                                config.llmCircuitBreaker(0, 10, 5)));
        stall = true;
        reply = completion("{\"status\":\"UNSUPPORTED\"}");
        assertTimeout(
                java.time.Duration.ofMillis(520),
                () -> assertThrows(IllegalStateException.class, () -> model.interpret(INPUT)));
        assertThrows(IllegalStateException.class, () -> model.interpret(INPUT));
        assertEquals(1, calls.get());
    }

    @Test
    void malformedOrOversizedCompletionsFailClosedWithoutPayloadLogs(CapturedOutput output) {
        var model = live();
        for (String invalid :
                List.of(
                        PRIVATE,
                        "{}",
                        completion(PRIVATE),
                        completion("{\"sql\":42,\"parameters\":[]}"),
                        completion(
                                "{\"sql\":\"\",\"parameters\":[],\"secret\":\"" + PRIVATE + "\"}"),
                        completion("{\"status\":\"UNSUPPORTED\"}" + PRIVATE),
                        completion(
                                "{\"sql\":\"SELECT "
                                        + "1".repeat(150_000)
                                        + "\",\"parameters\":[]}"))) {
            reply = invalid;
            var failure = assertThrows(IllegalStateException.class, () -> model.interpret(INPUT));
            assertFalse(failure.toString().contains(PRIVATE));
        }
        assertEquals(7, calls.get());
        assertFalse(output.getAll().contains(PRIVATE));
        assertFalse(output.getAll().contains(SECRET));
    }

    @Test
    void geminiRequiresTheTrustedEndpointAndANonemptyKey() {
        String url = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";
        assertDoesNotThrow(() -> transport(url, SECRET));
        assertThrows(IllegalArgumentException.class, () -> transport(url, ""));
        assertThrows(IllegalArgumentException.class, () -> transport(url.replace("googleapis.com", "example.org"), SECRET));
        assertThrows(IllegalArgumentException.class, () -> transport(url + "?key=bad", SECRET));
    }

    @Test
    void refusesNonlocalPlaintextAndUnsafeConfiguration() {
        for (String url :
                List.of(
                        "http://remote.example" + PATH,
                        endpoint + "?key=" + SECRET,
                        "https://user:password@example.com" + PATH,
                        "file:///tmp/model",
                        "invalid",
                        "")) {
            var e =
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> intentFor(transport(url, SECRET)));
            assertFalse(e.toString().contains(SECRET));
        }
        var badKey =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                intentFor(transport(endpoint, SECRET + "\u0001")));
        assertFalse(badKey.getMessage().contains(SECRET));
        assertEquals(0, calls.get());
    }
}
