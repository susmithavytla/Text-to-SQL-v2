package com.example.texttosql.service.question;

import com.example.texttosql.dto.QueryResult;
import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessServerHandler;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpStatelessServerTransport;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Host-only MCP boundary. No listener and no model callbacks. The two tools accept
 * empty arguments. Their typed request and result travel only in the local transport
 * context, so SQL, identity and rows cannot be supplied or read through JSON-RPC.
 */
@Component
final class QueryMcp {
    private static final String REPORT = "buildAndRunReport";
    private static final String SAMPLES = "readApprovedCategories";
    private final SqlGuard guard;
    private final SafeQueryExecutor executor;
    private final QueryBudget budget;
    private final LocalTransport transport = new LocalTransport();

    QueryMcp(SqlGuard guard, SafeQueryExecutor executor, QueryBudget budget) {
        this.guard = guard;
        this.executor = executor;
        this.budget = budget;
        McpServer.async(transport).serverInfo("protected-reports", "1.0")
                .toolCall(tool(REPORT, "Rebuild and run the host-bound report."),
                        (ctx, call) -> Mono.fromCallable(() -> dispatch(ctx, call)))
                .toolCall(tool(SAMPLES, "Read permitted categories for the host-bound plan."),
                        (ctx, call) -> Mono.fromCallable(() -> dispatch(ctx, call)))
                .build();
        var initialized = (McpSchema.InitializeResult) transport.send(McpTransportContext.EMPTY,
                "initialize", Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "report-host", "version", "1.0")));
        if (initialized.capabilities().tools() == null) throw unavailable();
    }

    // These fields distinguish SQL approval, planning and actual answer execution.
    static final class Attempt {
        boolean validated;
        boolean executed;
    }

    record Report(ApprovedQuery query, QueryResult result) {}

    private abstract static sealed class Job<T> permits Build, Sample {
        final DomainCatalog catalog;
        final UserScope scope;
        T result;
        RuntimeException failure;
        boolean used;

        Job(DomainCatalog catalog, UserScope scope) {
            this.catalog = catalog;
            this.scope = scope;
        }
    }

    private static final class Build extends Job<Report> {
        final QueryIntent intent;
        final Attempt attempt;

        Build(DomainCatalog catalog, UserScope scope, QueryIntent intent,
              Attempt attempt) {
            super(catalog, scope);
            this.intent = intent;
            this.attempt = attempt;
        }
    }

    private static final class Sample extends Job<Map<String, List<String>>> {
        final DomainCatalog.Role role;
        final Set<String> selected;

        Sample(DomainCatalog catalog, UserScope scope, DomainCatalog.Role role, Set<String> selected) {
            super(catalog, scope);
            this.role = role;
            this.selected = selected == null ? null : Set.copyOf(selected);
        }
    }

    ApprovedQuery compile(QueryPlan plan) {
        return guard.check(JooqReportBuilder.build(plan), plan);
    }

    Report report(DomainCatalog catalog, UserScope scope, QueryIntent intent,
                  Attempt attempt) {
        return invoke(REPORT, new Build(catalog, scope, intent, attempt));
    }

    Map<String, List<String>> samples(DomainCatalog catalog, DomainCatalog.Role role,
                                      UserScope scope, Set<String> selected) {
        return invoke(SAMPLES, new Sample(catalog, scope, role, selected));
    }

    private <T> T invoke(String name, Job<T> job) {
        var context = McpTransportContext.create(Map.of("job", job));
        var result = (McpSchema.CallToolResult) transport.send(context, "tools/call",
                Map.of("name", name, "arguments", Map.of()));
        if (job.failure != null) throw job.failure;
        if (!Boolean.FALSE.equals(result.isError()) || job.result == null) throw unavailable();
        return job.result;
    }

    private McpSchema.CallToolResult dispatch(McpTransportContext context, McpSchema.CallToolRequest call) {
        if (!(context.get("job") instanceof Job<?> job) || job.used
                || call.arguments() == null || !call.arguments().isEmpty()) return receipt(false);
        job.used = true;
        try (var lease = budget.acquire(job.scope)) {
            if (job instanceof Build build && REPORT.equals(call.name())) {
                // Revalidate even on a cache hit. SqlGuard constructs the SELECT from
                // verified AST clauses. Only the locally compiled candidate reaches the verifier.
                var plan = QueryPlan.validate(build.catalog, build.scope, build.intent);
                var approved = compile(plan);
                build.attempt.validated = true;
                var rows = executor.execute(approved, build.scope,
                        build.catalog.security().maximumRows(), () -> build.attempt.executed = true);
                build.result = new Report(approved, rows);
            } else if (job instanceof Sample sample && SAMPLES.equals(call.name())) {
                sample.result = SampleValues.collect(executor, sample.catalog, sample.role,
                        sample.scope, sample.selected);
            } else {
                throw Decision.forbidden();
            }
            return receipt(true);
        } catch (RuntimeException failure) {
            // Keep the typed cause inside the host. Never put a driver's error on the wire.
            job.failure = failure;
            return receipt(false);
        }
    }

    private static McpSchema.Tool tool(String name, String description) {
        return McpSchema.Tool.builder().name(name).description(description)
                .inputSchema(new McpSchema.JsonSchema("object", Map.of(), List.of(), false, null, null))
                .build();
    }

    private static McpSchema.CallToolResult receipt(boolean ok) {
        return McpSchema.CallToolResult.builder().isError(!ok)
                .addTextContent(ok ? "Complete" : "Refused").build();
    }

    private static Decision unavailable() {
        return new Decision(503, "QUERY_GATEWAY_UNAVAILABLE", "The reporting service is unavailable.");
    }

    private static final class LocalTransport implements McpStatelessServerTransport {
        private final AtomicLong ids = new AtomicLong();
        private McpStatelessServerHandler handler;

        @Override
        public void setMcpHandler(McpStatelessServerHandler handler) {
            this.handler = handler;
        }

        @Override
        public Mono<Void> closeGracefully() {
            return Mono.empty();
        }

        Object send(McpTransportContext context, String method, Map<String, Object> params) {
            Long id = ids.incrementAndGet();
            var request = new McpSchema.JSONRPCRequest("2.0", method, id, params);
            // Synchronous local dispatch. No background retry of a database operation.
            var response = handler.handleRequest(context, request).block();
            if (response == null || response.error() != null
                    || response.result() == null || !id.equals(response.id())) throw unavailable();
            return response.result();
        }
    }
}
