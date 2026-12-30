# Private query MCP

The [metadata server](MCP.md) supports live interpretation. The internal query server accepts only a host-bound job. Other applications can use the opt-in [report MCP endpoint](REPORT-TOOL.md), which authenticates each caller and creates that job on the server.

## Trace a report

For “How many loans did we issue in January 2026?”, the model or cache supplies only a typed intent. A caller can also submit a versioned intent and question through the external endpoint.

1. Spring Security establishes the login and role. The host verifies domain approvals, catalog version and physical schema, screens the question and checks wording and follow-up constraints.
2. The host passes a validated intent into QueryMcp. [JooqReportBuilder](../src/main/java/com/example/texttosql/service/question/JooqReportBuilder.java) renders one parameterized SELECT from catalog identifiers, composite keys, approved expressions and typed bindings. SqlGuard checks the full syntax tree before JDBC can run it.
3. [QueryBudget](../src/main/java/com/example/texttosql/service/question/QueryBudget.java) checks rolling request counts and active work atomically before the reporting connection opens. It releases concurrency permits on success and failure. Failed attempts still count toward the rate limit.
4. [QueryPlan](../src/main/java/com/example/texttosql/service/question/QueryPlan.java) rechecks role grants, metric rules, requested fields and join paths. [SqlGuard](../src/main/java/com/example/texttosql/service/question/SqlGuard.java) parses one supported SELECT. It checks projections, predicates, ordering and typed bindings and rebuilds the executable statement from verified clauses. Only this rebuilt query reaches the restricted reader.
5. [SafeQueryExecutor](../src/main/java/com/example/texttosql/service/question/SafeQueryExecutor.java) verifies the dedicated read-only PostgreSQL role and transaction, binds scope locally and checks active row security on the selected relations and required policy dependencies.
6. [QueryCostGuard](../src/main/java/com/example/texttosql/service/question/QueryCostGuard.java) requests `EXPLAIN (FORMAT JSON)` with the same named parameters, scope, connection and transaction. It never requests `ANALYZE`. It checks estimates for the entire plan tree, including nested work below an aggregate. The full plan may contain literals and stays inside the service.
7. If every check passes, JDBC runs the approved query with the original typed bindings. The server applies the smaller of the catalog cap and 200 rows. It reads at most one extra row to detect truncation. Successful reads alone can populate the cache or advance a conversation.

The overview prevalidates its complete batch. The internal category reader remains private. The interpretation path never reads or transmits sampled rows.

## Operator settings

Use environment variables for the JAR or the private `.env` for Compose and the Mac launchers. Restart the application after changing them. The defaults are starting values for the synthetic data. Adjust them with representative plans and workload measurements.

| Variable | Default | Meaning |
|---|---:|---|
| `QUERY_MAX_COST` | 100000 | Largest estimated PostgreSQL total cost at any node, in optimizer units |
| `QUERY_MAX_PLAN_ROWS` | 1000000 | Sum of estimated row counts across the plan tree |
| `QUERY_MAX_PLAN_NODES` | 128 | Total nodes, including subplans |
| `QUERY_MAX_PLAN_JOINS` | 24 | Nested loop, hash join and merge join nodes |
| `QUERY_MAX_PLAN_DEPTH` | 32 | Plan levels including the root |
| `QUERY_USER_PER_MINUTE` | 120 | Starts per login within the domain and tenant over a rolling minute |
| `QUERY_TENANT_PER_MINUTE` | 600 | Starts per domain and tenant over a rolling minute |
| `QUERY_USER_CONCURRENCY` | 2 | Simultaneous operations per login |
| `QUERY_TENANT_CONCURRENCY` | 8 | Simultaneous operations per domain and tenant |
| `QUERY_GLOBAL_CONCURRENCY` | 16 | Simultaneous operations per application process |

A category lookup, an answer and each overview report count separately. Login, schema inspection, catalog administration and model calls are outside this reporting budget. Session rotation cannot reset the quota. The counters are local to the JVM and reset on restart. Multiple replicas need coordinated quotas or an upstream limiter.

PostgreSQL has a two-second timeout **per statement**, a one-second lock wait limit, 4 MiB work memory per operation and no parallel gather workers on this reporting transaction. JDBC uses a three-second connection timeout and a six-second socket timeout. Estimates can be inaccurate, especially with stale statistics or correlated data. Cost units do not measure milliseconds. The row sum is a heuristic and cannot bound every inner loop. EXPLAIN and execution may plan separately. These controls do not provide a hard CPU, total memory, disk or end-to-end time budget. Use database resource isolation for production workloads.

## What a refusal looks like

| Status | Reason | Outcome |
|---|---|---|
| 403 | `FORBIDDEN` | Role, sensitivity or row security checks failed |
| 422 | `UNAPPROVED_SQL` | SQL structure or bindings failed validation |
| 422 | `QUERY_TOO_EXPENSIVE` | Estimated work failed a limit. Narrow the report |
| 429 | `QUERY_BUSY` or `QUERY_RATE_LIMIT` | Retry after active work ends or the rolling window advances |
| 503 | `PLAN_UNAVAILABLE`, `DATABASE_ERROR` or `QUERY_GATEWAY_UNAVAILABLE` | Planning, database or transport failure. No fallback execution |

For an over-budget answer, `execution.sqlValidated` is true and `execution.executed` is false. The response withholds SQL, bindings and business rows. The [captured refusals](query-budget-results.json) show a denied exact cache hit with a two-attempt allowance and a report stopped by a cost threshold of one. Both use a disposable database and synthetic data.
