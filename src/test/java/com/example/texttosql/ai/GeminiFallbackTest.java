package com.example.texttosql.ai;

import com.example.texttosql.config.LiveModelConfig;
import com.example.texttosql.exception.ModelQuotaException;
import com.example.texttosql.dto.ai.DraftInput;
import com.example.texttosql.mcp.MetadataMcp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.client.circuitbreaker.CircuitBreaker;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GeminiFallbackTest {
    private static final String PRIMARY = "gemini-flash-latest";
    private static final String BACKUP = "gemini-flash-lite-latest";
    private static final GeminiFallback ROUTES = GeminiFallback.configure(PRIMARY, BACKUP);
    private static final Duration LIMIT = Duration.ofSeconds(60);
    private static final HttpRequest REQUEST = HttpRequest.newBuilder(ROUTES.primary())
            .timeout(LIMIT).header("x-goog-api-key","synthetic")
            .POST(HttpRequest.BodyPublishers.ofString("scoped")).build();

    private static class Stub extends ProviderHttp {
        final List<HttpRequest> sent = new ArrayList<>();
        final Queue<Integer> statuses = new ArrayDeque<>();
        final Queue<byte[]> replies = new ArrayDeque<>();
        byte[] answer = new byte[]{1};

        Stub(CircuitBreaker breaker, Integer... status) {
            super(LIMIT, breaker, ROUTES);
            statuses.addAll(List.of(status));
        }

        @Override @SuppressWarnings("unchecked")
        CompletableFuture<HttpResponse<byte[]>> dispatch(HttpRequest request) {
            sent.add(request);
            int status = statuses.remove();
            if (status == -1) return CompletableFuture.failedFuture(new HttpTimeoutException("timeout"));
            HttpResponse<byte[]> response = mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(status);
            when(response.body()).thenReturn(status == 200 && !replies.isEmpty() ? replies.remove() : answer);
            return CompletableFuture.completedFuture(response);
        }

        List<URI> routes() { return sent.stream().map(HttpRequest::uri).toList(); }
    }

    private void run(int retries, Consumer<CircuitBreaker> check) {
        new ApplicationContextRunner().withUserConfiguration(LiveModelConfig.class)
                .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
                .withPropertyValues("app.resilience.retry-delay-ms=1","app.resilience.max-retries="+retries)
                .run(ctx -> check.accept(ctx.getBean(CircuitBreaker.class)));
    }

    @ParameterizedTest @ValueSource(ints={408,500,502,503,504,-1})
    void retriesOnlyFailedRoundThenRestoresPrimary(int code) {
        run(1, breaker -> {
            var http = new Stub(breaker,code,200,200);
            assertArrayEquals(http.answer,http.exchange(REQUEST));
            http.exchange(REQUEST);
            assertEquals(List.of(ROUTES.primary(),ROUTES.secondary(),ROUTES.primary()),http.routes());
            var retry = http.sent.get(1);
            assertEquals(REQUEST.headers(),retry.headers());
            assertSame(REQUEST.bodyPublisher().orElseThrow(),retry.bodyPublisher().orElseThrow());
            assertEquals(REQUEST.timeout(),retry.timeout());
        });
    }

    @ParameterizedTest @ValueSource(ints={400,401,403,404,429})
    void neverSwitchesOnInvalidCredentialsOrQuota(int code) {
        run(1, breaker -> {
            var http = new Stub(breaker,code,code);
            assertThrows(IllegalStateException.class, () -> http.exchange(REQUEST));
            assertEquals(Collections.nCopies(code==429 ? 2 : 1,ROUTES.primary()),http.routes());
        });
    }

    @ParameterizedTest @ValueSource(ints={0,1})
    void exhaustedBudgetOpensSharedCircuit(int retries) {
        run(retries, breaker -> {
            var http = new Stub(breaker,503,503,200);
            assertThrows(IllegalStateException.class, () -> http.exchange(REQUEST));
            assertThrows(IllegalStateException.class, () -> http.exchange(REQUEST));
            assertEquals(1+retries,http.sent.size());
        });
    }

    @Test void dailyQuotaSurvivesSdkWrappingAndStopsFurtherDispatch() {
        run(1, breaker -> {
            var http = new Stub(breaker,429,200);
            http.answer = """
                    {"error":{"details":[{"violations":[{"quotaId":"GenerateRequestsPerDayPerProjectPerModel"}]},
                    {"retryDelay":"9120s"}]}}
                    """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(9120, ProviderHttp.dailyQuotaDelay(http.answer));
            try (var provider = NativeProvider.create(NativeProvider.Kind.GEMINI,PRIMARY,"synthetic","",LIMIT,http)) {
                var model = new NativeIntentModel(provider,new MetadataMcp());
                var input = new DraftInput("Count parcels",
                        "{\"tables\":[{\"name\":\"parcels\",\"columns\":[{\"name\":\"weight\"}]}]}",
                        DraftInput.Attempt.INITIAL);
                for (int i=0; i<2; i++) {
                    var error = assertThrows(RuntimeException.class, () -> model.interpret(input));
                    assertTrue(ModelQuotaException.causedBy(error), error.getClass().getName());
                }
                assertEquals(List.of(ROUTES.primary()),http.routes());
            } catch (Exception e) { throw new AssertionError(e); }
        });
    }

    @Test void temporaryOrMalformedLimitsAreNotDaily() {
        assertEquals(-1, ProviderHttp.dailyQuotaDelay("not JSON".getBytes()));
        assertEquals(-1, ProviderHttp.dailyQuotaDelay("""
                {"error":{"details":[{"violations":[{"quotaId":"RequestsPerMinute"}]},{"retryDelay":"1s"}]}}
                """.getBytes()));
    }

    @Test void cannotRedirectApiKeyOrReenterPrimary() {
        assertNull(GeminiFallback.configure(PRIMARY,""));
        for (String name : List.of(PRIMARY,"gemini-../escape","https://example.org","gemini-a?key=x"))
            assertThrows(IllegalArgumentException.class, () -> GeminiFallback.configure(PRIMARY,name));
        var other = HttpRequest.newBuilder(URI.create("https://example.org")).build();
        assertThrows(IllegalStateException.class, () -> ROUTES.retry(other));
    }

    private static byte[] response(Map<String,?> part) {
        return JsonMapper.builder().build().writeValueAsBytes(Map.of("candidates",
                List.of(Map.of("index",0,"finishReason","STOP",
                        "content",Map.of("role","model","parts",List.of(part))))));
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void fallbackResolutionRequiresPriorMetadataEvidence(boolean withEvidence) {
        run(1, breaker -> {
            var http = withEvidence ? new Stub(breaker,200,503,200) : new Stub(breaker,503,200);
            if (withEvidence) {
                http.replies.add(response(Map.of("functionCall", Map.of("name","getMetadata",
                        "args",Map.of("tables",List.of("parcels"))))));
            }
            http.replies.add(response(Map.of("text","{\"status\":\"RESOLVED\",\"operation\":\"COUNT\",\"table\":\"parcels\"}")));
            try (var provider = NativeProvider.create(NativeProvider.Kind.GEMINI,PRIMARY,"synthetic","",LIMIT,http)) {
                var model = new NativeIntentModel(provider,new MetadataMcp());
                var input = new DraftInput("Count parcels",
                        "{\"tables\":[{\"name\":\"parcels\",\"columns\":[{\"name\":\"weight\"}]}]}",
                        DraftInput.Attempt.INITIAL);
                if (withEvidence) {
                    assertEquals("parcels",model.interpret(input).table());
                    assertEquals(List.of(ROUTES.primary(),ROUTES.primary(),ROUTES.secondary()),http.routes());
                } else {
                    assertThrows(IllegalStateException.class, () -> model.interpret(input));
                    assertEquals(List.of(ROUTES.primary(),ROUTES.secondary()),http.routes());
                }
            } catch (Exception e) { throw new AssertionError(e); }
        });
    }
}
