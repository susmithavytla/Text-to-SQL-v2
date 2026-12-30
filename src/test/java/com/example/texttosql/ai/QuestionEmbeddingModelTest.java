package com.example.texttosql.ai;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

@ExtendWith(OutputCaptureExtension.class)
class QuestionEmbeddingModelTest {
    private static final String KEY = "test-only-embedding-token";
    private static final String QUESTION = "private-marker for embedding tests";
    private static final String MODEL = "test-embedding";
    private final JsonMapper json = JsonMapper.builder().build();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<String> auth = new AtomicReference<>();
    private final AtomicReference<String> body = new AtomicReference<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile boolean stall;
    private volatile int status = 200;
    private volatile String reply =
            """
            {"data":[{"index":0,"embedding":[0.25,-0.75,0]}]}
            """;
    private HttpServer server;
    private String url;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/embeddings";
        server.createContext(
                "/v1/embeddings",
                exchange -> {
                    try (exchange) {
                        calls.incrementAndGet();
                        auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                        body.set(
                                new String(
                                        exchange.getRequestBody().readAllBytes(),
                                        StandardCharsets.UTF_8));
                        if (status == 307) exchange.getResponseHeaders().set("Location", url);
                        exchange.sendResponseHeaders(status, 0);
                        if (stall) release.await(8, TimeUnit.SECONDS);
                        exchange.getResponseBody().write(reply.getBytes(StandardCharsets.UTF_8));
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                    }
                });
        server.start();
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
    }

    @Test
    void embedsOneQuestionAndExcludesDocumentMetadataAndSecrets(CapturedOutput output) {
        EmbeddingModel model = new QuestionEmbeddingModel(json, url, MODEL, KEY);
        float[] actual = model.embed(new Document(QUESTION, Map.of("tenant", "private")));
        assertArrayEquals(new float[] {0.25f, -0.75f, 0}, actual);
        assertEquals(
                json.valueToTree(Map.of("input", QUESTION, "model", MODEL)),
                json.readTree(body.get()));
        assertEquals("Bearer " + KEY, auth.get());
        assertEquals(1, calls.get());
        assertFalse(output.getAll().contains(KEY));
        assertFalse(output.getAll().contains(QUESTION));
    }

    @Test
    void localProviderWithoutKeyAcceptsSingleUnindexedVector() {
        reply = "{\"data\":[{\"embedding\":[-1.25,3]}]}";
        var model = new QuestionEmbeddingModel(json, url, MODEL, "");
        assertArrayEquals(new float[] {-1.25f, 3f}, model.embed(QUESTION));
        assertNull(auth.get());
        assertThrows(IllegalArgumentException.class, () -> model.embed(" "));
        assertThrows(IllegalArgumentException.class, () -> model.embed(List.of("one", "two")));
        assertEquals(1, calls.get());
    }

    @Test
    void rejectsUntrustedConfigurationBeforeSendingAnything() {
        for (String invalid :
                List.of(
                        "http://example.org/v1/embeddings",
                        "https://user:pass@example.org/v1/embeddings",
                        "invalid",
                        url + "?key=abc",
                        url + "#invalid",
                        url + "/redirect",
                        url.replace("/v1/", "/v2/"))) {
            var error =
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> new QuestionEmbeddingModel(json, invalid, MODEL, KEY));
            assertFalse(error.toString().contains(invalid));
        }
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new QuestionEmbeddingModel(
                                json, "https://example.org/v1/embeddings", MODEL, ""));
        assertThrows(
                IllegalArgumentException.class,
                () -> new QuestionEmbeddingModel(json, url, MODEL, "bad\nkey"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new QuestionEmbeddingModel(json, url, "", KEY));
        assertEquals(0, calls.get());
    }

    @Test
    void rejectsInvalidOrOversizedVectors() {
        var model = new QuestionEmbeddingModel(json, url, MODEL, "");
        for (String vector :
                List.of(
                        "[]",
                        "[0,-0.0]",
                        "[1,null]",
                        "[1,\"2\"]",
                        "[1e100]",
                        "{}",
                        "[true,1]",
                        "[[1]]",
                        "[" + "1,".repeat(8192) + "1]")) {
            reply = "{\"data\":[{\"embedding\":" + vector + "}]}";
            assertThrows(IllegalStateException.class, () -> model.embed(QUESTION));
        }
    }

    @Test
    void rejectsWrongResponseShapeAndOversizedChunkedBody(CapturedOutput output) {
        var model = new QuestionEmbeddingModel(json, url, MODEL, KEY);
        for (String invalid :
                List.of(
                        "",
                        "private-marker-bad-json",
                        "{}",
                        "{\"error\":\"denied\",\"data\":[{\"embedding\":[2]}]}",
                        "{\"data\":[]}",
                        "{\"data\":[{\"embedding\":[1],\"index\":1}]}",
                        "{\"data\":[{\"embedding\":[1]},{\"embedding\":[2]}]}",
                        " ".repeat(132000) + reply)) {
            reply = invalid;
            var error = assertThrows(IllegalStateException.class, () -> model.embed(QUESTION));
            assertFalse(error.toString().contains("private-marker"));
            assertNull(error.getCause());
        }
        assertFalse(output.getAll().contains("private-marker"));
        assertFalse(output.getAll().contains(KEY));
    }

    @Test
    void neverFollowsRedirectsOrRetriesErrors() {
        var model = new QuestionEmbeddingModel(json, url, MODEL, KEY);
        status = 307;
        assertThrows(IllegalStateException.class, () -> model.embed(QUESTION));
        status = 429;
        assertThrows(IllegalStateException.class, () -> model.embed(QUESTION));
        assertEquals(2, calls.get());
    }

    @Test
    void boundsTimeWaitingForTheBodyEvenAfterHeadersArrive() {
        var model = new QuestionEmbeddingModel(json, url, MODEL, KEY);
        stall = true;
        assertTimeout(
                Duration.ofSeconds(5),
                () -> assertThrows(IllegalStateException.class, () -> model.embed(QUESTION)));
        assertEquals(1, calls.get());
    }
}
