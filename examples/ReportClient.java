import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Standalone Java 17 client. Requires the MCP Java SDK and its Jackson transport on the classpath. */
public class ReportClient {
    static String env(String name) {
        return Objects.requireNonNull(System.getenv(name), "Set " + name);
    }

    public static void main(String[] args) {
        URI base = URI.create(env("REPORT_BASE_URL"));
        if (!"https".equals(base.getScheme()) && !("http".equals(base.getScheme())
                && Set.of("127.0.0.1", "localhost").contains(base.getHost())))
            throw new IllegalArgumentException("Use HTTPS outside loopback");
        if (args.length != 1) throw new IllegalArgumentException("Supply one question");
        String login = env("REPORT_USER") + ":" + env("REPORT_PASSWORD");
        String token = Base64.getEncoder().encodeToString(login.getBytes(StandardCharsets.UTF_8));
        var transport = HttpClientStreamableHttpTransport.builder(base.toString())
                .endpoint("/api/mcp").openConnectionOnStartup(false).resumableStreams(false)
                .supportedProtocolVersions(List.of("2025-06-18"))
                .customizeRequest(b -> b.header("Authorization", "Basic " + token)
                        .header("X-Requested-With", "XMLHttpRequest")).build();
        var client = McpClient.sync(transport).build();
        try {
            client.initialize();
            var tools = client.listTools().tools();
            if (tools.stream().noneMatch(t -> "buildAndRunReport".equals(t.name())))
                throw new IllegalStateException("Report tool unavailable");
            var result = client.callTool(new McpSchema.CallToolRequest(
                    "buildAndRunReport", Map.of("question", args[0])));
            if (Boolean.TRUE.equals(result.isError())) throw new IllegalStateException("Report refused");
            System.out.println(((McpSchema.TextContent) result.content().get(0)).text());
        } finally {
            client.closeGracefully();
        }
    }
}
