package com.example.texttosql.ai;

import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.mcp.MetadataMcp;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class MetadataTurnTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final MetadataMcp MCP = new MetadataMcp();
    private static final String VIEW = """
            {"tables":[{"name":"parcels","columns":[{"name":"weight"}]}],
             "businessDefinitions":[{"table":"parcels","id":"shipped"}]}
            """;

    private static void call(MetadataTurn turn, String id, List<Object> messages) {
        var function = Map.of("name","getMetadata","arguments","{\"tables\":[\"parcels\"]}");
        var tool = Map.of("type","function","id",id,"function",function);
        turn.respond(JSON.valueToTree(Map.of("message",Map.of("tool_calls",List.of(tool),"content","do not replay"),
                "finish_reason","tool_calls")),messages);
    }

    @Test void onlyGeminiReplaysTheSignatureAndNeverArbitraryProviderData() {
        for (boolean gemini : List.of(true, false)) {
            var turn = new MetadataTurn(MCP.open(VIEW));
            var messages = new ArrayList<Object>();
            var fn = Map.of("name","getMetadata","arguments","{\"tables\":[\"parcels\"]}");
            var tool = Map.of("id","call_1","type","function","function",fn,
                    "extra_content",Map.of("google",Map.of("thought_signature","opaque","other","discard")));
            turn.respond(JSON.valueToTree(Map.of("message",Map.of("tool_calls",List.of(tool)),
                    "finish_reason","tool_calls")), messages, gemini);
            assertEquals(gemini, messages.toString().contains("opaque"));
            assertFalse(messages.toString().contains("discard"));
            assertEquals(gemini, JSON.valueToTree(messages).at("/1/name").isString());
        }
    }

    @Test void resolutionRequiresReturnedEvidenceForTheActualTableMetricAndJoins() {
        var turn = new MetadataTurn(MCP.open(VIEW));
        String body = "{\"status\":\"RESOLVED\",\"table\":\"parcels\",\"metric\":\"shipped\"}";
        var intent = JSON.readValue(body, QueryIntent.class);
        assertThrows(IllegalStateException.class, () -> turn.verify(intent));
        var messages = new ArrayList<Object>();
        call(turn,"call_a",messages);
        assertFalse(messages.toString().contains("do not replay"));
        turn.verify(intent);
        for (var invalid : List.of(body.replace("parcels","items"),body.replace("shipped","received"),
                body.replace("}",",\"joins\":[\"unknown\"]}")))
            assertThrows(IllegalStateException.class, () -> turn.verify(JSON.readValue(invalid,QueryIntent.class)));
    }

    @Test void rejectsDuplicateIdsAndBoundsRequests() {
        var turn = new MetadataTurn(MCP.open(VIEW));
        var messages = new ArrayList<Object>();
        call(turn,"one",messages);
        assertThrows(IllegalStateException.class, () -> call(turn,"one",messages));
        for (int i=0;i<5;i++) call(turn,"call_"+i,messages);
        assertThrows(IllegalStateException.class, () -> call(turn,"extra",messages));
        assertEquals(12,messages.size());
    }

    @Test void oversizedToolResponseNeverEntersPrompt() {
        var turn = new MetadataTurn(MCP.open(VIEW.replace("weight","X".repeat(66000))));
        var messages = new ArrayList<Object>();
        assertThrows(IllegalStateException.class, () -> call(turn,"oversize",messages));
        assertTrue(messages.isEmpty());
    }
}
