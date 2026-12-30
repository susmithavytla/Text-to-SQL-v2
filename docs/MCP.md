# On-demand metadata in live mode

This page covers the model-facing server. The separate [private query MCP](QUERY-MCP.md) builds and protects reporting reads in both modes.

The model discovers relevant metadata and returns a typed intent. For application-to-application reporting see [the separate report tool](REPORT-TOOL.md).

## Follow one question

An employee asks “How many loans did we issue in January 2026?”

1. The app checks authentication, scope, metadata, schema, input and the plan cache. An exact or semantic hit needs no chat request. Java still checks and runs the approved SQL against current data.
2. On a miss, the provider receives the screened question, tool definitions, a short discovery instruction, UTC date, access mode and row limit. An explicit follow-up can also include the previous validated intent. No list of tables or columns is attached.
3. The model can request `searchMetadata` with `{"query":"new loans"}`. The result contains at most five permitted names and descriptions. A model that already knows the name can skip search.
4. The model requests `getMetadata` with `{"tables":["loans"]}`. It receives the selected table’s permitted column metadata, declared categories, approved groupings and relevant definitions. Related table names help it find joins. Full join details require both ends in the same request. A question requiring multiple tables may need another lookup.
5. Java validates the proposed intent, then QueryMcp compiles a parameterized SELECT with jOOQ.
6. Java validates SQL independently. The restricted PostgreSQL reader enforces row security. Answer rows stay out of the model conversation.

## Cost

Native Spring AI clients use independent requests. A search leaves only getMetadata available. After that lookup the model has no tools. A direct lookup skips search. The compatible adapter can continue discovery within the six-call budget.

Search, lookup and a final answer take three provider requests. Direct lookup and a final answer take two. Both are one logical interpretation. Java compilation adds no provider request. Exact and eligible semantic hits skip interpretation.

## Boundaries and failure behavior

- [MetadataMcp](../src/main/java/com/example/texttosql/mcp/MetadataMcp.java) uses the MCP Java SDK stateless server and an in-process JSON-RPC transport. It negotiates capabilities and issues `tools/list` locally. The chat adapter translates provider function requests into `tools/call`. No network MCP endpoint or separate service is exposed.
- The authenticated host supplies one request-local projection through the SDK transport context. Tool arguments cannot change domain, version, role, tenant or identity. There is no SQL or general database tool. [CatalogSlice](../src/main/java/com/example/texttosql/mcp/CatalogSlice.java) searches authorized catalog words and synonyms. It has no JDBC access. Restricted structural keys retain their join-only marking.
- Arguments reject extra keys, duplicate JSON keys, invalid types and unknown table names. Each detail call accepts one to four unique names. Search uses up to 160 characters. The model may still ask for more permitted metadata than strictly necessary. Missing synonyms or an incomplete join path can prevent resolution.
- [MetadataTurn](../src/main/java/com/example/texttosql/ai/MetadataTurn.java) limits each interpretation to six sequential tool calls and 64 KiB of cumulative tool results. It rejects duplicate call IDs and resolved tables, metrics or join IDs without returned evidence. Invalid exchanges stop with a sanitized model error before execution. The application never retries by sending the full catalog.
- [ProviderHttp](../src/main/java/com/example/texttosql/ai/ProviderHttp.java) applies the shared timeout, retry and circuit breaker to every provider round. The timeout is per attempt. The tool transcript is discarded after interpretation. The existing local 128 KiB catalog limit remains in effect.
- [LiveQuestionPipelineTest](../src/test/java/com/example/texttosql/service/question/LiveQuestionPipelineTest.java) checks the actual HTTP messages and library joins with a simulated tool-calling provider. [MetadataMcpTest](../src/test/java/com/example/texttosql/mcp/MetadataMcpTest.java) checks concurrent isolation and invalid arguments. [MetadataTurnTest](../src/test/java/com/example/texttosql/ai/MetadataTurnTest.java) checks evidence and limits.

## Run it

Use the [live configuration](../README.md#2-choose-how-to-run-questions) with a chat-completions provider that supports JSON output, sequential function calls and tool messages. No MCP-specific environment variables are needed. The Mac live launcher uses the same code. The default offline demo replays approved recordings and does not exercise MCP. To trace retrieval without sending data externally, run the [integration tests](../README.md#evaluation-evidence) and inspect the simulated requests in the library test.
