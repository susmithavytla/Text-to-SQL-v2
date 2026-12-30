package com.example.texttosql.controller;

import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.QuestionUsers;
import com.example.texttosql.service.question.QuestionService;
import com.example.texttosql.web.RequestTrace;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.*;

/** Stateless MCP Streamable HTTP, JSON responses only. Never export the private sample tool. */
@RestController
@ConditionalOnProperty(name = "app.report-mcp.enabled", havingValue = "true")
public final class ReportMcpController {
    private static final String VERSION = "2025-06-18";
    private static final String TOOL = "buildAndRunReport";
    private final QuestionService service;
    private final QuestionUsers users;
    private final JsonMapper json;

    public ReportMcpController(QuestionService service, QuestionUsers users, JsonMapper json) {
        this.service = service;
        this.users = users;
        this.json = json;
    }

    private record Envelope(String jsonrpc, JsonNode id, String method, JsonNode params) {}
    private record Arguments(String question, QueryIntent intent, Integer catalogVersion) {}

    @PostMapping(path = "/api/mcp", consumes = "application/json", produces = "application/json")
    public ResponseEntity<?> handle(HttpServletRequest req, Authentication actor) throws IOException {
        String version = req.getHeader("MCP-Protocol-Version");
        if (version != null && !VERSION.equals(version)) return ResponseEntity.badRequest().build();
        byte[] bytes = req.getInputStream().readNBytes(16385);
        if (bytes.length > 16384) return ResponseEntity.status(413).build();
        Envelope message;
        try {
            message = json.readValue(bytes, Envelope.class);
        } catch (JacksonException invalid) {
            return ResponseEntity.badRequest().build();
        }
        if (message == null || !"2.0".equals(message.jsonrpc()) || message.method() == null
                || (message.params() != null && !message.params().isObject()))
            return ResponseEntity.badRequest().build();
        var id = message.id();
        if (id == null && message.method().startsWith("notifications/"))
            return ResponseEntity.accepted().build();
        if (id == null || !(id.isIntegralNumber() || id.isString() && id.asString().length() <= 128))
            return ResponseEntity.badRequest().build();
        Object result;
        switch (message.method()) {
            case "initialize" -> result = Map.of("protocolVersion", VERSION,
                    "capabilities", Map.of("tools", Map.of("listChanged", false)),
                    "serverInfo", Map.of("name", "protected-reports", "version", "1.0"));
            case "ping" -> result = Map.of();
            case "tools/list" -> result = Map.of("tools", List.of(definition()));
            case "tools/call" -> {
                var params = message.params();
                if (params == null || !TOOL.equals(params.path("name").asString(""))
                        || !params.path("arguments").isObject()
                        || !Set.of("name", "arguments", "_meta").containsAll(params.propertyNames()))
                    return error(id, -32602, "Invalid tool or arguments");
                Arguments args;
                try {
                    args = json.treeToValue(params.get("arguments"), Arguments.class);
                } catch (JacksonException bad) {
                    return error(id, -32602, "Invalid report arguments");
                }
                if (args.question() == null || args.question().isBlank() || args.question().length() > 500
                        || (args.intent() == null) != (args.catalogVersion() == null))
                    return error(id, -32602, "Check question, intent and catalogVersion");
                var scope = users.resolve(actor);
                try {
                    if (args.intent() == null) {
                        var answer = service.ask(scope, scope.domainId(), args.question(), RequestTrace.id());
                        result = answer.execution().executed() && "COMPLETED".equals(answer.status())
                                ? content(false, Map.of("catalogVersion", answer.version(), "result", answer.result()))
                                : content(true, Map.of("status", answer.status(), "message", answer.message()));
                    } else {
                        var rows = service.report(scope, args.question(), args.intent(), args.catalogVersion());
                        result = content(false, Map.of("catalogVersion", args.catalogVersion(), "result", rows));
                    }
                } catch (Decision denied) {
                    result = content(true, Map.of("code", denied.code()));
                } catch (RuntimeException unavailable) {
                    result = content(true, Map.of("code", "REPORT_UNAVAILABLE"));
                }
            }
            default -> { return error(id, -32601, "Method not found"); }
        }
        return ResponseEntity.ok(Map.of("jsonrpc", "2.0", "id", id, "result", result));
    }

    private Map<String, Object> content(boolean failed, Object payload) {
        return Map.of("isError", failed, "content", List.of(Map.of("type", "text",
                "text", json.writeValueAsString(payload))));
    }

    private static ResponseEntity<?> error(JsonNode id, int code, String message) {
        return ResponseEntity.ok(Map.of("jsonrpc", "2.0", "id", id,
                "error", Map.of("code", code, "message", message)));
    }

    private static Map<String, Object> object(Map<String, ?> properties, String... required) {
        return Map.of("type", "object", "properties", properties, "required", List.of(required),
                "additionalProperties", false);
    }

    private static Map<String, Object> definition() {
        var text = Map.of("type", "string");
        var number = Map.of("type", "integer", "minimum", 1);
        var fields = new LinkedHashMap<String, Object>();
        fields.put("status", Map.of("type", "string", "enum", List.of("RESOLVED")));
        fields.put("operation", Map.of("type", "string", "enum", List.of("DETAIL","COUNT","SUM","CALCULATE")));
        for (String key : List.of("metric","table","dateColumn","component")) fields.put(key, text);
        for (String key : List.of("from","until","asOf")) fields.put(key, Map.of("type","string","format","date"));
        for (String key : List.of("fields","groupBy","joins")) fields.put(key, Map.of("type","array","items",text));
        fields.put("sort", Map.of("type","string","enum", List.of("ASC","DESC")));
        fields.put("limit", number);
        fields.put("filters", Map.of("type","array","items", object(
                Map.of("column", text, "op", text, "value", text), "column","op")));
        return Map.of("name", TOOL, "description",
                "Read a report in your signed-in scope. Supply a question alone, or also a complete intent and its active catalogVersion. Never send SQL.",
                "inputSchema", object(Map.of("question", Map.of("type","string","maxLength",500,"minLength",1),
                        "intent", object(fields, "status","operation","table"), "catalogVersion", number), "question"));
    }
}
