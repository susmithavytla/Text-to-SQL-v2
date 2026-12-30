# Use the report tool from another app

The Spring Boot application hosts an optional, stateless MCP endpoint at `POST /api/mcp`. It supports the 2025-06-18 protocol, JSON responses, initialization, notifications, ping, tool discovery and tool calls. It has no event stream, resumable session or OAuth login. A client must support custom headers and HTTP Basic. The internal metadata and category tools stay private.

## Start and connect

Set `REPORT_MCP_ENABLED=true` in the application environment or Compose .env, then restart the application. For Compose run `docker compose up -d --build`. Leave this flag off when no client needs it. Use HTTPS outside loopback. Provision a separate question login with the appropriate grants for each caller. Never share a privileged service account among end users. Keep credentials in the client secret store, outside prompts.

Configure the client for Streamable HTTP with the endpoint URL and these headers.

- `Authorization: Basic <base64 of username:password>`
- `X-Requested-With: XMLHttpRequest`
- `Content-Type: application/json`
- `Accept: application/json, text/event-stream`
- `MCP-Protocol-Version: 2025-06-18` after negotiation

Browser sessions, browser origins and admin-only accounts cannot call this endpoint. Each request authenticates again. Only send returned rows to a destination authorized to see the caller's data. An external AI client may forward tool results to its provider.

## Try it from a terminal

With banking v1 published, set REPORT_USER to a branch employee login. curl prompts for its password on each command. Adjust the base URL to match your deployment.

```sh
export REPORT_USER=employee
export REPORT_URL=http://127.0.0.1:8080/api/mcp
report_rpc() {
  curl -sS --user "$REPORT_USER" "$REPORT_URL" \
    -H 'Content-Type: application/json' -H 'X-Requested-With: XMLHttpRequest' \
    -H 'Accept: application/json, text/event-stream' \
    -H 'MCP-Protocol-Version: 2025-06-18' --data "$1"
}
report_rpc '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"report-client","version":"1"}}}'
report_rpc '{"jsonrpc":"2.0","method":"notifications/initialized"}'
report_rpc '{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}'
report_rpc '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"buildAndRunReport","arguments":{"question":"How many loans did we issue in January 2026?"}}}'
```

Read the JSON string in `result.content[0].text`. A successful call returns catalogVersion and result with columns, rows, rowCount and truncated. Check HTTP status, JSON-RPC error and result.isError before using data. A notification receives HTTP 202.

## Bring your own interpretation

An app that already knows the active catalog can avoid interpretation by supplying a complete intent and its catalogVersion together. The version below assumes v1. Use the current published version in your environment.

```json
{
  "jsonrpc": "2.0", "id": 4, "method": "tools/call",
  "params": {
    "name": "buildAndRunReport",
    "arguments": {
      "question": "How many loans did we issue in January 2026?",
      "catalogVersion": 1,
      "intent": {
        "status": "RESOLVED", "operation": "COUNT",
        "table": "loans", "metric": "issued_loans",
        "from": "2026-01-01", "until": "2026-02-01"
      }
    }
  }
}
```

The signed-in login fixes the domain and scope. The service rejects stale catalog versions. It checks wording, allowed operations, definitions, relationships and grants. A direct proposal bypasses model interpretation and does not populate the question cache or conversation history. A question alone uses the normal service, including its cache and configured live or offline interpreter. Calls are standalone. Neither path accepts raw SQL, supplied bindings, connection details or scope overrides.

[QueryMcp](../src/main/java/com/example/texttosql/service/question/QueryMcp.java) enforces admission and revalidates the plan. [JooqReportBuilder](../src/main/java/com/example/texttosql/service/question/JooqReportBuilder.java) renders names, joins and named parameters without opening a connection. SqlGuard independently checks the parsed SELECT. JDBC executes under row security only after the [plan checks](QUERY-MCP.md). Results omit SQL, parameters, identities and request history.

The compiler handles detail, grouped counts and sums, ranking, composite joins, ratios and temporal balances. New domains can use those operations through metadata. Additional query shapes such as common table expressions and window functions require explicit compiler and verifier support.

## Java client

[ReportClient.java](../examples/ReportClient.java) is a separate MCP SDK client with no application imports. After building the app, run the example from the repository root. Supply REPORT_PASSWORD through the environment or a secret manager.

```sh
export REPORT_BASE_URL=http://127.0.0.1:8080
export REPORT_USER=employee
mkdir -p target/report-client
unzip -oq target/platform.jar 'BOOT-INF/lib/*' -d target/report-client
java -cp 'target/report-client/BOOT-INF/lib/*' examples/ReportClient.java 'How many loans did we issue in January 2026?'
```

This example uses the MCP Java SDK 0.18.3 libraries packaged with the application. Set the client to use JSON POST requests without an initial event stream. The example prints the returned report, so run it in a private terminal.
