package com.example.texttosql.controller;

import static org.junit.jupiter.api.Assertions.*;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.example.texttosql.DatabaseLogins;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.UUID;

@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "logging.level.com.example.texttosql=DEBUG")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
class OnboardingHttpTest {
    private static final String PASSWORD = DatabaseLogins.PASSWORD;
    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();
    @LocalServerPort int port;

    @DynamicPropertySource
    static void testSettings(DynamicPropertyRegistry r) {
        DatabaseLogins.configure(r);
    }

    @Test
    void servesOnlyHealthWithoutAuthentication() throws Exception {
        assertEquals(200, send("/actuator/health", null, false, false).statusCode());
        assertEquals(401, send("/", null, false, false).statusCode());
        assertEquals(401, send("/api/domains/travel", null, false, false).statusCode());
        assertEquals(401, send("/api/domains", "{}", false, true).statusCode());
        assertEquals(403, send("/api/domains", sample(), true, false).statusCode());
        assertEquals(200, send("/", null, true, false).statusCode());
        assertEquals(200, send("/samples/banking-v1.json", null, true, false).statusCode());
    }

    @Test
    void returnsSafeErrorsForBadOrUnexpectedJson() throws Exception {
        for (String body :
                new String[] {
                    "{",
                    "null",
                    "{\"password\":\"example-do-not-echo\"}",
                    sample() + " {}",
                    sample().replace("\"version\": 1", "\"version\": 1, \"version\": 2"),
                    sample().replace("\"version\": 1", "\"version\": 1.8"),
                    sample().replace("\"version\": 1", "\"version\": \"1\"")
                }) {
            var error = post(body);
            assertEquals(400, error.statusCode(), error.body());
            assertFalse(error.body().contains("example-do-not-echo"));
            assertFalse(error.body().contains("Exception"));
            assertId(error);
        }
        assertEquals(413, post(" ".repeat(1_048_577)).statusCode());
    }

    @Test
    void checksTheLiveSchemaAndPersistsExactlyOneActiveVersion() throws Exception {
        var current = send("/api/domains/travel", null, true, false);
        assertTrue(current.statusCode() == 200 || current.statusCode() == 404);
        int version =
                current.statusCode() == 200
                        ? json.readTree(current.body()).get("version").asInt() + 1
                        : 1;
        String body = sample().replace("\"version\": 1", "\"version\": " + version);
        var answer = post(body);
        assertEquals(201, answer.statusCode(), answer.body());
        assertId(answer);
        assertEquals("ACTIVE", json.readTree(answer.body()).get("status").asString());
        assertEquals(409, post(body).statusCode());
        var bad =
                body.replace("\"version\": " + version, "\"version\": " + (version + 1))
                        .replace("\"type\": \"TEXT\"", "\"type\": \"VARCHAR(40)\"");
        assertEquals(422, post(bad).statusCode());
        var read = send("/api/domains/travel", null, true, false);
        assertEquals(200, read.statusCode());
        assertEquals(version, json.readTree(read.body()).get("version").asInt());
        assertEquals(
                403,
                post(body.replace("\"schema\": \"travel\"", "\"schema\": \"platform\""))
                        .statusCode());
    }

    @Test
    void traceShowsTheFailingStageWithoutLoggingJsonOrPasswords(CapturedOutput output)
            throws Exception {
        String marker = "private-" + UUID.randomUUID();
        var answer =
                post(
                        sample().replace("Travel reservations", marker)
                                .replace(
                                        "\"category\": \"AGGREGATION\"",
                                        "\"category\": \"INVALID\""));
        assertEquals(422, answer.statusCode(), answer.body());
        String id = answer.headers().firstValue("X-Request-Id").orElseThrow();
        String trace =
                output.getAll()
                        .lines()
                        .filter(line -> line.contains(id))
                        .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(trace.contains("Validating domain=travel"));
        assertTrue(trace.contains("Checking business definitions"));
        assertTrue(trace.contains("code=INVALID_CATALOG"));
        assertFalse(output.getAll().contains(marker));
        assertFalse(output.getAll().contains(PASSWORD));
    }

    @Test
    void rejectsANumberWhereTheCatalogRequiresText() throws Exception {
        var reply = post(sample().replace("\"Travel reservations\"", "123"));
        assertEquals(400, reply.statusCode(), reply.body());
    }

    private String sample() throws Exception {
        return Files.readString(Path.of("samples/travel-v1.json"));
    }

    private void assertId(HttpResponse<String> response) {
        var id = response.headers().firstValue("X-Request-Id").orElseThrow();
        UUID.fromString(id);
        assertEquals(id, json.readTree(response.body()).get("requestId").asString());
    }

    private HttpResponse<String> post(String body) throws Exception {
        return send("/api/domains", body, true, true);
    }

    private HttpResponse<String> send(String path, String body, boolean auth, boolean ajax)
            throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (auth)
            builder.header(
                    "Authorization",
                    "Basic "
                            + Base64.getEncoder()
                                    .encodeToString(("admin:" + PASSWORD).getBytes(UTF_8)));
        if (ajax) builder.header("X-Requested-With", "XMLHttpRequest");
        if (body != null)
            builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
