package com.example.texttosql.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessServerHandler;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpStatelessServerTransport;
import reactor.core.publisher.Mono;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Embedded stateless MCP server and local JSON-RPC client. No socket, model-supplied
 * credentials or shared "current user". The trusted host binds one projection per call.
 */
public final class MetadataMcp implements McpStatelessServerTransport {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private final AtomicLong ids = new AtomicLong();
    private McpStatelessServerHandler handler;
    private final List<Map<String,Object>> tools;

    public MetadataMcp() {
        var search = tool("searchMetadata", "Search permitted table names, descriptions, synonyms, fields and business terms. Use concise topic keywords. Returns candidate names, not rows.",
                "query", Map.of("type","string","minLength",1,"maxLength",160));
        var details = tool("getMetadata", "Fetch permitted columns, rules, groupings and joins for one to four exact table names. Include both ends of every needed join. No data rows.",
                "tables", Map.of("type","array","items",Map.of("type","string"),"minItems",1,"maxItems",4,"uniqueItems",true));
        McpServer.sync(this).serverInfo("authorized-metadata","1.0")
                .toolCall(search, MetadataMcp::invoke)
                .toolCall(details, MetadataMcp::invoke).build();
        var empty = McpTransportContext.EMPTY;
        var init = (McpSchema.InitializeResult) request(empty, "initialize",
                Map.of("protocolVersion","2025-06-18","capabilities",Map.of(),
                        "clientInfo",Map.of("name","question-service","version","1.0")));
        if (init.capabilities().tools() == null) throw invalid();
        // The SDK stateless handler has no session or initialized notification handler.
        // Discovery is safe once initialize has successfully negotiated tool support.
        var listed = (McpSchema.ListToolsResult) request(empty,"tools/list",Map.of());
        tools = listed.tools().stream().map(t -> Map.<String,Object>of("type","function","function",
                Map.of("name",t.name(),"description",t.description(),"parameters",
                        Map.of("type","object","properties",t.inputSchema().properties(),
                                "required",t.inputSchema().required(),"additionalProperties",false)))).toList();
    }

    private static McpSchema.Tool tool(String name, String description, String key, Map<String,Object> schema) {
        return McpSchema.Tool.builder().name(name).description(description)
                .inputSchema(new McpSchema.JsonSchema("object", Map.of(key,schema),
                        List.of(key),false,null,null)).build();
    }

    private static McpSchema.CallToolResult invoke(McpTransportContext context, McpSchema.CallToolRequest call) {
        try {
            var catalog = (CatalogSlice) context.get("projection");
            String result = JSON.writeValueAsString(catalog.select(call.name(),call.arguments()));
            return McpSchema.CallToolResult.builder().addTextContent(result).isError(false).build();
        } catch (RuntimeException denied) {
            return McpSchema.CallToolResult.builder().addTextContent("Metadata unavailable").isError(true).build();
        }
    }

    private Object request(McpTransportContext context, String method, Map<String,Object> params) {
        var id = ids.incrementAndGet();
        var response = handler.handleRequest(context,
                new McpSchema.JSONRPCRequest("2.0",method,id,params)).block(TIMEOUT);
        if (response == null || response.error() != null || !Long.valueOf(id).equals(response.id()))
            throw invalid();
        return response.result();
    }

    @Override public void setMcpHandler(McpStatelessServerHandler handler) { this.handler = handler; }
    @Override public Mono<Void> closeGracefully() { return Mono.empty(); }

    public Session open(String authorizedCatalog) {
        return new Session(new CatalogSlice(JSON.readTree(authorizedCatalog)));
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Invalid metadata tool exchange.");
    }

    public final class Session {
        private final CatalogSlice projection;
        private Session(CatalogSlice projection) { this.projection = projection; }
        public List<Map<String,Object>> tools() { return tools; }
        public String header() { return JSON.writeValueAsString(projection.header()); }

        public String call(String name, String arguments) {
            try {
                if (!("getMetadata".equals(name) || "searchMetadata".equals(name))
                        || arguments.length() > 1024) throw invalid();
                var args = JSON.readValue(arguments, Map.class);
                var ctx = McpTransportContext.create(Map.of("projection",projection));
                var result = (McpSchema.CallToolResult) request(ctx,"tools/call",
                        Map.of("name",name,"arguments",args));
                if (!Boolean.FALSE.equals(result.isError()) || result.content().size()!=1
                        || !(result.content().get(0) instanceof McpSchema.TextContent content)) throw invalid();
                return content.text();
            } catch (RuntimeException rejected) {
                throw invalid();
            }
        }
    }
}
