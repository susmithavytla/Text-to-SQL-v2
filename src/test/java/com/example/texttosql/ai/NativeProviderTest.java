package com.example.texttosql.ai;

import com.example.texttosql.dto.ai.DraftInput;
import com.example.texttosql.mcp.MetadataMcp;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.json.JsonMapper;

import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class NativeProviderTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final DraftInput INPUT = new DraftInput("Count parcels",
            """
            {"tables":[{"name":"parcels","columns":[{"name":"weight"}]}]}
            """, DraftInput.Attempt.INITIAL);
    private static final Duration TIMEOUT = Duration.ofSeconds(4);

    private static class Fixture extends ProviderHttp {
        final Queue<String> replies = new ArrayDeque<>();
        final List<HttpRequest> requests = new ArrayList<>();
        Fixture() { super(TIMEOUT, null); }
        @Override byte[] exchange(HttpRequest request) {
            requests.add(request);
            return replies.remove().getBytes(StandardCharsets.UTF_8);
        }

        String body(int index) {
            var subscriber = HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8);
            requests.get(index).bodyPublisher().orElseThrow().subscribe(
                    new java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer>() {
                        public void onSubscribe(java.util.concurrent.Flow.Subscription s) { subscriber.onSubscribe(s); }
                        public void onNext(java.nio.ByteBuffer data) { subscriber.onNext(List.of(data)); }
                        public void onError(Throwable error) { subscriber.onError(error); }
                        public void onComplete() { subscriber.onComplete(); }
                    });
            return subscriber.getBody().toCompletableFuture().join();
        }

        void reply(NativeProvider.Kind kind, String tool, Object value) {
            boolean text = tool == null;
            if (kind == NativeProvider.Kind.OPENAI) {
                var message = new LinkedHashMap<String,Object>();
                message.put("role","assistant");
                if (text) message.put("content",value);
                else message.put("tool_calls",List.of(Map.of("type","function","id","req_" + tool,
                        "function",Map.of("name",tool,"arguments",JSON.writeValueAsString(value)))));
                replies.add(JSON.writeValueAsString(Map.of("id","msg","object","chat.completion",
                        "created",1,"model","unit","choices",List.of(Map.of("index",0,
                        "finish_reason",text ? "stop" : "tool_calls","message",message)))));
            } else {
                var part = text ? Map.of("text", value) : Map.of("functionCall", Map.of("name",tool,"args",value));
                replies.add(JSON.writeValueAsString(Map.of("candidates",List.of(Map.of("index",0,
                        "content",Map.of("role","model","parts",List.of(part)),"finishReason","STOP")))));
            }
        }
    }

    @ParameterizedTest @EnumSource(value=NativeProvider.Kind.class, names={"OPENAI","GEMINI"})
    void selectsEvidenceThenReturnsStrictIntent(NativeProvider.Kind kind) throws Exception {
        var http = new Fixture();
        http.reply(kind,"searchMetadata",Map.of("query","parcels"));
        http.reply(kind,"getMetadata",Map.of("tables", List.of("parcels")));
        http.reply(kind,null,"{\"status\":\"RESOLVED\",\"operation\":\"COUNT\",\"table\":\"parcels\"}");
        String modelName = kind == NativeProvider.Kind.GEMINI ? "gemini-flash-latest" : "unit";
        try (var provider = NativeProvider.create(kind,modelName,"synthetic","",TIMEOUT,http)) {
            var intent = new NativeIntentModel(provider,new MetadataMcp()).interpret(INPUT);
            assertEquals("parcels",intent.table());
            assertEquals(3,http.requests.size());
            assertTrue(http.body(0).contains("searchMetadata"));
            assertFalse(http.body(0).contains("weight"));
            assertTrue(http.body(1).contains("getMetadata"));
            assertTrue(http.body(2).contains("weight"));
            assertFalse(JSON.readTree(http.body(2)).has("tools"));
            assertTrue(http.body(2).contains(kind == NativeProvider.Kind.OPENAI ? "json_object" : "application/json"));
            for (var request : http.requests) {
                if (kind == NativeProvider.Kind.GEMINI) {
                    assertEquals("/v1beta/models/gemini-flash-latest:generateContent", request.uri().getPath());
                }
                assertEquals(TIMEOUT,request.timeout().orElseThrow());
                assertEquals(kind==NativeProvider.Kind.OPENAI ? "api.openai.com" :
                        "generativelanguage.googleapis.com", request.uri().getHost());
                assertFalse(request.uri().toString().contains("synthetic"));
            }
        }
    }

    @ParameterizedTest @EnumSource(value=NativeProvider.Kind.class, names={"OPENAI","GEMINI"})
    void rejectsExtraSqlEvenAfterAuthorizedLookup(NativeProvider.Kind kind) throws Exception {
        var http = new Fixture();
        http.reply(kind,"getMetadata",Map.of("tables", List.of("parcels")));
        http.reply(kind,null,"{\"status\":\"RESOLVED\",\"table\":\"parcels\",\"sql\":\"unexpected\"}");
        try (var provider = NativeProvider.create(kind,"unit","synthetic","",TIMEOUT,http)) {
            var model = new NativeIntentModel(provider,new MetadataMcp());
            assertThrows(IllegalStateException.class, () -> model.interpret(INPUT));
            assertEquals(2, http.requests.size());
        }
    }

    @ParameterizedTest @EnumSource(value=NativeProvider.Kind.class, names={"OPENAI","GEMINI"})
    void rejectsUnevidencedResolutionAndUnexpectedTool(NativeProvider.Kind kind) throws Exception {
        var http = new Fixture();
        http.reply(kind,null,"{\"status\":\"RESOLVED\",\"table\":\"parcels\"}");
        http.reply(kind,"executeSql",Map.of());
        try (var provider = NativeProvider.create(kind,"unit","synthetic","",TIMEOUT,http)) {
            var model = new NativeIntentModel(provider,new MetadataMcp());
            assertThrows(IllegalStateException.class, () -> model.interpret(INPUT));
            assertThrows(IllegalStateException.class, () -> model.interpret(INPUT));
            assertEquals(2,http.requests.size());
        }
    }
}
