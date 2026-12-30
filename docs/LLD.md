# Low-level design · Text to SQL v2.11

[Windows, Linux and macOS setup](SETUP.md) · [High-level design](HLD.md) · [Trade-offs and omissions](TRADE-OFFS.md) · [Class walkthrough](CLASS-WALKTHROUGH.md) · [Verification](VERIFICATION.md)

**When can a model suggestion reach PostgreSQL?** A [SqlCandidate](../src/main/java/com/example/texttosql/dto/ai/SqlCandidate.java) is untrusted. The question service must establish what the user may ask, independently verify the proposed SQL and execute it with the signed-in user's database scope. The same checks apply when a plan comes from memory.

## Java components and interfaces

[PlatformApplication](../src/main/java/com/example/texttosql/PlatformApplication.java) starts component scanning at `com.example.texttosql`. Spring selects the model implementations using `app.model`. Production code depends on the interfaces below. The solid arrows show the main constructor dependencies, and the dashed arrows show implementations.

[Open the class diagram as an SVG](diagrams/interfaces.svg)

```mermaid
classDiagram
    class IntentModel {
        <<interface>>
        +interpret(DraftInput) QueryIntent
    }
    ReportMcpController --> QuestionService
    QuestionController --> QuestionService
    QuestionService --> QuestionResolver
    QuestionService --> ConversationMemory
    QuestionService --> QueryPlanCache
    QuestionService --> QueryMcp
    QueryMcp --> JooqReportBuilder
    QueryMcp --> SqlGuard
    QueryMcp --> SafeQueryExecutor
    QuestionResolver --> IntentModel
    IntentModel <|.. NativeIntentModel
    IntentModel <|.. SpringAiIntentModel
    IntentModel <|.. OfflineSqlModel
```

| Contract | Live mode | Offline mode |
|---|---|---|
| [IntentModel](../src/main/java/com/example/texttosql/ai/IntentModel.java) | [NativeIntentModel](../src/main/java/com/example/texttosql/ai/NativeIntentModel.java) or [SpringAiIntentModel](../src/main/java/com/example/texttosql/ai/SpringAiIntentModel.java) requests a typed interpretation. | [OfflineSqlModel](../src/main/java/com/example/texttosql/demo/OfflineSqlModel.java) matches a reviewed recording by sample, role, question and previous intent, if any. |
| Query compilation | [JooqReportBuilder](../src/main/java/com/example/texttosql/service/question/JooqReportBuilder.java) | Shared by live, offline, dashboard and [external MCP](REPORT-TOOL.md) reports |

StructuredModelClient accepts only a typed QueryIntent. Unexpected keys, including SQL and parameter arrays, fail closed.

## HTTP contracts and identity

[RequestTrace](../src/main/java/com/example/texttosql/web/RequestTrace.java) assigns an `X-Request-Id` before authentication. [SecurityConfig](../src/main/java/com/example/texttosql/config/SecurityConfig.java) separates browser sessions from stateless HTTP Basic requests. Browser clients fetch a CSRF token from `GET /api/session` and refresh it after login. Script clients use `X-Requested-With: XMLHttpRequest` on JSON POST routes. [QuestionUsers](../src/main/java/com/example/texttosql/security/QuestionUsers.java) implements `UserDetailsService` and loads the login at authentication time. The principal carries a server-owned `UserScope` containing the role, domain, tenant, exactly one subject or unit for question users, and the current revision UUID.

[IdentityBootstrap](../src/main/java/com/example/texttosql/config/IdentityBootstrap.java) inserts the initial administrator and optional examples in a transaction. [AccountController](../src/main/java/com/example/texttosql/controller/AccountController.java) delegates live writes to [AccountService](../src/main/java/com/example/texttosql/service/AccountService.java). The service checks the role against server approvals, validates password length in characters and UTF-8 bytes and supplies the BCrypt hash to [IdentityStore](../src/main/java/com/example/texttosql/repository/IdentityStore.java). PostgreSQL checks target membership. A duplicate username leaves the existing record untouched.

[SessionRevisionFilter](../src/main/java/com/example/texttosql/security/SessionRevisionFilter.java) runs after Spring loads the security context. Its single database check covers enabled status, the current scope target and the revision. On revocation it clears the authentication and invalidates the session before the question service, cache or model can run. An identity store outage during sign-in or session verification returns HTTP 503. Incorrect credentials return HTTP 401. The filter skips `POST /logout` so Spring Security can clear the session locally after validating the CSRF token. See the [authentication sequence](AUTHENTICATION.md#authentication-sequence) and [rendered diagram](diagrams/authentication.svg).

| Route | Access and input | Success |
|---|---|---|
| `GET /api/admin/access-options` | Admin | 200, approved domain, role and scope types |
| `POST /api/admin/users` | Admin, login and scope JSON up to 8 KiB | 201, created |
| `POST /api/admin/users/{username}/status` | Admin, enabled flag | 204, status updated |
| `POST /api/admin/users/{username}/password` | Admin, replacement password | 204, previous sessions revoked |
| `POST /api/domains` | Admin, catalog JSON up to 1 MiB | 201, `Publication` and a `Location` header |
| `GET /api/domains/{domainId}` | Admin, authorized domain | 200, active `DomainCatalog` |
| `GET /api/questions/context` | `ASK` authority | 200, role, domain, mode, version and examples |
| `GET /api/questions/overview` | `ASK`, no parameters or body | 200, scoped reports, or 204 when unavailable |
| `POST /api/questions` | `ASK`, [QuestionRequest](../src/main/java/com/example/texttosql/dto/QuestionRequest.java) up to 8 KiB | 200, [QuestionResponse](../src/main/java/com/example/texttosql/dto/QuestionResponse.java) with an answer or clarification |

[QuestionController](../src/main/java/com/example/texttosql/controller/QuestionController.java) accepts `domainId`, `question` and an optional `conversationId`. [JsonConfig](../src/main/java/com/example/texttosql/config/JsonConfig.java) rejects unknown fields, duplicate keys, trailing input and scalar coercion. A submitted role, tenant or `previousIntent` therefore fails decoding. [OverviewService](../src/main/java/com/example/texttosql/service/question/OverviewService.java) uses predefined reports for matching demo catalogs and verifies every selected report before executing the first.

### Structured conversation memory

Omit `conversationId` to start a new question. To refine a completed answer, pass its latest `conversationId` unchanged alongside the new question. A malformed UUID fails request decoding with HTTP 400. The browser sends this ID only after the user selects **Ask a follow-up**. It displays the previous metric and period and can offer `followUpExamples` for a recorded demo. **Start a new question** clears the tab's reference. Refreshing the page also discards it.

[ConversationMemory](../src/main/java/com/example/texttosql/cache/ConversationMemory.java) keeps a bounded map in the application process. Each entry holds a digest of the authenticated `UserScope`, complete catalog and browser session identity, a private cache partition UUID, one validated `QueryIntent` and the time of the successful turn. Stateless scripts use a separate sessionless scope. Model context excludes the conversation ID, prior SQL, result rows and prior raw questions.

| Event | State transition |
|---|---|
| Start | A standalone question has no prior intent. After success, the server can issue an opaque UUID. |
| Continue | `begin` checks the owner and expiry and reserves the ID for one writer. Revalidate the prior intent against the active catalog and grants before use. The lock is released during model and database calls. |
| Unknown, superseded, busy, expired or wrong owner | Return the same `409 CONVERSATION_UNAVAILABLE` before cache lookup, model calls or answer SQL. Do not reveal whether another user owns the ID. |
| Clarification, refusal or failure | `Turn.close()` releases the reservation. The saved intent and expiry remain unchanged. The client can retry an otherwise valid ID. |
| Successful execution, including an empty result | `Turn.complete(intent)` replaces the old ID and intent atomically. The returned ID is the only valid one for the next turn. The private partition remains stable. |
| Capacity or expiry | Default limits are 256 entries and 900 seconds since the last successful turn. Setting either `app.conversations.max-entries` or `app.conversations.ttl-seconds` to zero disables memory. The store evicts the oldest idle entry first. If all slots are reserved, a new answer can finish without an ID. |

[FollowUpGuard](../src/main/java/com/example/texttosql/service/question/FollowUpGuard.java) compares two independently validated intents after the wording checks. The table, metric, operation, calculation component, detail fields, ordering and limit must agree. Existing filters, groupings and joins must survive. A follow-up can change the period, add a named grouping or narrow the report using a declared category. New joins must support the requested refinement. A bare month such as “February” can inherit the year only from a prior interval within one calendar year. An unsupported change requires clarification or a fresh question.

For example, “What about February?” after a January loan count retains the count operation. The same words after a January deposit sum retain the sum operation. The server derives these choices from the saved intent and the current catalog. The client cannot supply a replacement plan.

### How a follow-up adds a join

For the banking v1 **employee** example, ask **What was the total deposit amount in January 2026?** and then **Only savings accounts.** The [catalog](../samples/banking-v1.json) defines `posted_inflows` on `deposits`, allows `deposits_to_accounts` and lists `SAVINGS` as a permitted value of `accounts.kind`. The controller accepts the current wording and the latest ID. The saved intent remains server-side.

| Stage | Decision |
|---|---|
| Prior intent | The first successful report summed posted deposits from January 1 inclusive to February 1 exclusive. It used no explicit SQL join. |
| Metadata discovery | A live model can request `deposits` and `accounts` together through `getMetadata`. The tool returns the permitted relationship and declared categories. |
| Interpretation | The model proposes the same complete intent plus `joins = ["deposits_to_accounts"]` and the filter `accounts.kind EQ SAVINGS`. Offline mode replays [the same structured proposal](../src/main/resources/recordings.json). |
| Authorization | `QueryPlan` checks the role grants on both tables, the allowed metric path, the relationship direction, the visible column and the declared category. It adds the metric’s intrinsic POSTED condition. |
| Category and follow-up validation | `QuestionEvidence` checks named categories on permitted related tables for both initial and follow-up aggregates. If the model omits the account join and savings filter, the service requests clarification. `FollowUpGuard` also checks which previous constraints must survive a change of month. |
| SQL validation | `SqlGuard` compares both join key pairs, every predicate, the typed bindings and the aggregate projection. An incomplete join stops with `422 UNAPPROVED_SQL`. |
| Execution | `SafeQueryExecutor` verifies row policies, then reads data in the current scope. Each posted transaction contributes once. The branch 10 sum changes from ₹20,000 to ₹15,000. |

The following SQL illustrates the second turn. Actual aliases and parameter names are chosen by the compiler.

```sql
SELECT COALESCE(SUM(x.amount), 0) AS total
FROM banking.deposits x
JOIN banking.accounts a
  ON x.bank_id = a.bank_id
 AND x.account_id = a.account_id
WHERE x.status = :p0
  AND x.posted_on >= :p1
  AND x.posted_on < :p2
  AND a.kind = :p3
```

| Binding | Type | January | After “What about February?” |
|---|---|---|---|
| `p0` | TEXT | POSTED | POSTED |
| `p1` | DATE | 2026-01-01 | 2026-02-01 |
| `p2` | DATE | 2026-02-01 | 2026-03-01 |
| `p3` | TEXT | SAVINGS | SAVINGS |

The third turn keeps the relationship and filters, returning ₹750. [QuestionsHttpTest](../src/test/java/com/example/texttosql/controller/QuestionsHttpTest.java) checks both branches and two account holders. [LiveQuestionPipelineTest](../src/test/java/com/example/texttosql/service/question/LiveQuestionPipelineTest.java) exercises the same algorithm with an uploaded library catalog and simulated provider. A grouping by genre requires `checkouts_to_books` on `network_id`, `site_id` and `book_no`. Omitting the site key fails validation. A corrected retry using the same prior ID yields HISTORY 2 and SCIENCE 1.

## Publishing a catalog

1. [DomainController](../src/main/java/com/example/texttosql/controller/DomainController.java) reads the bounded body into [DomainCatalog](../src/main/java/com/example/texttosql/entity/DomainCatalog.java), a Java record containing table, relationship, business definition and security records. Spring JDBC persists the whole snapshot.
2. [CatalogService](../src/main/java/com/example/texttosql/service/catalog/CatalogService.java) checks the publisher through [SourcePolicy](../src/main/java/com/example/texttosql/security/SourcePolicy.java). [CatalogValidator](../src/main/java/com/example/texttosql/validation/CatalogValidator.java) and `RuleValidator` check definitions and references. Server approvals constrain the source, columns, sensitivity and grants. [SchemaInspector](../src/main/java/com/example/texttosql/repository/SchemaInspector.java) compares PostgreSQL types, nullability and ordered primary and foreign keys, including composite keys.
3. [JdbcCatalogStore](../src/main/java/com/example/texttosql/repository/JdbcCatalogStore.java) implements `CatalogWriter` and `CatalogReader`. Inside a `TransactionTemplate`, one SQL statement inserts JSONB into `platform.domain_versions` and advances `platform.active_domains` only to a higher version. The [registry schema](../db/init/01-registry.sql) derives the composite key `(domain_id, version)` from JSON. A duplicate or stale publication affects zero active rows, raises `VERSION_CONFLICT` and rolls back the insert.

The [publisher](../db/init/04-publisher.sql) has no business-row privileges. Each question reads one snapshot through `platform.active_catalogs`. A concurrent publication changes what subsequent requests read.

## One question, from input to result

Exact and compatible semantic hits skip interpretation. An intent match is detected after interpretation. All routes rebuild SQL.

[Open the request sequence as an SVG](diagrams/sequence.svg) · [See timeouts, retries and recovery](#live-model-failure-handling)

```mermaid
sequenceDiagram
    participant C as QuestionController
    participant S as QuestionService
    participant T as ConversationMemory
    participant K as QueryPlanCache
    participant D as Local MCP server
    participant M as Spring AI ChatClient
    participant B as Circuit breaker
    participant L as LLM provider
    participant Q as Private query MCP
    participant G as SqlGuard
    participant E as SafeQueryExecutor
    Note over M,L: Interpretation uses a circuit breaker.<br/>Exhausted retries open it for 30 s.<br/>Blocked or exhausted calls stop with 502 MODEL_ERROR.
    C->>S: Question and scope<br/>Optional conversation ID
    S->>S: Screen input and verify catalog and scope
    opt Explicit follow-up
        S->>T: Check owner and expiry<br/>Reserve one turn
        break Unavailable or busy
            T-->>S: Refuse continuation
            S-->>C: 409 CONVERSATION_UNAVAILABLE
        end
        T-->>S: Prior intent and partition
        S->>S: Revalidate prior intent
    end
    S->>K: Exact lookup in the scoped partition
    opt Standalone question and exact miss
        S->>K: Semantic lookup with qualifier checks
    end
    alt EXACT or SEMANTIC hit
        K-->>S: Cached intent
    else No match
        S->>M: Interpret with prior intent if present
        M->>B: Send question and tool definitions
        B->>L: HTTP request with 10 s timeout
        opt Timeout or transient failure
            B->>L: Retry once after 1 s
        end
        L-->>B: Completion
        B-->>M: Response
        loop Up to six sequential tool calls
            M->>D: tools/call with host-bound role projection
            D-->>M: Search hits or selected metadata
            M->>B: Continue with tool result
            B->>L: Same timeout and retry policy
            L-->>B: Tool request or final JSON
            B-->>M: Completion
        end
        M-->>S: QueryIntent
    end
    S->>S: Validate intent, grants and question evidence
    opt Follow-up
        S->>S: FollowUpGuard checks<br/>the requested change
    end
    opt Fresh interpretation
        S->>K: Match every validated intent field
        K-->>S: Matching intent or miss
    end
    S->>Q: buildAndRunReport with host-bound job
    Q->>Q: Acquire user, tenant and process permits
    Q->>Q: Recheck plan and compile using jOOQ
    Q->>G: Verify compiled SQL and typed binds
    G-->>Q: ApprovedQuery
    Q->>E: Bind reader scope and verify RLS
    E->>E: EXPLAIN JSON with identical parameters
    break Invalid or excessive plan
        E-->>Q: Stop before answer query
        Q-->>S: Release permits and return safe refusal
    end
    E->>E: Run capped read in same transaction
    E-->>Q: Fresh QueryResult
    Q-->>S: Release permits and return private result
    S->>K: Record success and cache eligible plans
    opt Memory enabled
        S->>T: Save validated intent
        T-->>S: New ID if available
    end
    S-->>C: Rows, explanation and optional next ID
```

| Boundary | Implementation and invariant |
|---|---|
| Input and context | [QuestionService](../src/main/java/com/example/texttosql/service/question/QuestionService.java) verifies the requested domain, catalog, policy and physical schema. [QuestionResolver](../src/main/java/com/example/texttosql/service/question/QuestionResolver.java) checks the 1–500 character input for unsafe instructions and likely private identifiers. [ModelContext](../src/main/java/com/example/texttosql/service/question/ModelContext.java) includes role-visible metadata and marks restricted join keys `joinOnly`. Each serialized context is limited to 128 KiB. Request logs correlate a user scope with a random process-local `scopeRef` that changes at restart. They omit raw user, tenant, subject and unit IDs. |
| Metadata discovery | [MetadataMcp](../src/main/java/com/example/texttosql/mcp/MetadataMcp.java) negotiates tool support and lists tools locally. [CatalogSlice](../src/main/java/com/example/texttosql/mcp/CatalogSlice.java) sees one filtered snapshot. [MetadataTurn](../src/main/java/com/example/texttosql/ai/MetadataTurn.java) checks call IDs, arguments, budgets and evidence. [Protocol and failure behavior](MCP.md) |
| Interpretation | `IntentModel.interpret` returns [QueryIntent](../src/main/java/com/example/texttosql/dto/ai/QueryIntent.java). [QueryPlan](../src/main/java/com/example/texttosql/service/question/QueryPlan.java) derives required joins, grants and predicates from metadata. [QuestionEvidence](../src/main/java/com/example/texttosql/service/question/QuestionEvidence.java) checks explicit periods, rankings, category filters, metric choices and named role groupings before intent cache lookup. Conflicting count and sum requests for a dual-purpose metric require clarification. |
| Host-only reporting | [QueryMcp](../src/main/java/com/example/texttosql/service/question/QueryMcp.java) admits the operation and binds a typed job. [Budget, plan checks and failure semantics](QUERY-MCP.md) apply to reports and category reads. |
| SQL approval | The host passes a validated intent into QueryMcp. [JooqReportBuilder](../src/main/java/com/example/texttosql/service/question/JooqReportBuilder.java) renders one parameterized SELECT from catalog identifiers, composite keys, approved expressions and typed bindings. SqlGuard checks the full syntax tree before JDBC can run it. |
| Execution | [SafeQueryExecutor](../src/main/java/com/example/texttosql/service/question/SafeQueryExecutor.java) opens a read-only transaction as [question_reader](../db/init/06-question-reader.sql). It binds scope locally on that connection, verifies active row security on selected and policy-dependent tables, and applies a two-second statement timeout. It fetches one extra row to detect truncation and returns at most `min(catalog limit, 200)` rows. |
| Explanation | [AnswerBuilder](../src/main/java/com/example/texttosql/service/question/AnswerBuilder.java) summarizes returned cells in Java. The response includes approved SQL, bindings, applied definitions, warnings and execution flags. The model never receives answer rows. |

### From model output to approved SQL

The SQL parser sees at most 8,192 characters, 600 whitespace-separated tokens and 16 levels of parentheses. The verifier translates named `TEXT`, `INTEGER` and `DATE` bindings into Java values. It matches predicates and joins against the catalog-derived obligations in the plan. Comments, multiple statements, unapproved expressions, missing join columns and unused parameters fail the check. The [library walkthrough](CLASS-WALKTHROUGH.md#7-check-the-compiled-query-independently) illustrates how these checks affect a count.

[QueryPlan](../src/main/java/com/example/texttosql/service/question/QueryPlan.java) rejects invalid combinations before compilation. Aggregate joins follow declared parent keys. A ratio starts at the shared parent, uses a single numerator path and fixes the entire denominator key through the join, period and component. Left joins preserve missing inputs. [ProjectionGuard](../src/main/java/com/example/texttosql/service/question/ProjectionGuard.java) checks the formula tree and the exact grouping columns. [QueryGuardTest](../src/test/java/com/example/texttosql/service/question/QueryGuardTest.java) exercises the following cases.

| Candidate | Outcome |
|---|---|
| Count January checkouts with `status = :p0` bound to `OPEN` and both date bounds | Eligible for approval after all other checks pass |
| Same dates with the `OPEN` predicate omitted | `422 UNAPPROVED_SQL`. The requested metric requires that predicate. |
| Join books by `book_no` alone | `422 UNAPPROVED_SQL`. The relationship also requires `network_id` and `site_id`. |
| Join another child collection to a target calculation | `422 INVALID_INTENT`. The extra path could multiply the numerator. |
| Use a required holder filter only in a detail report's `LEFT JOIN ... ON` | `422 UNAPPROVED_SQL`. Unmatched accounts would survive. Use an inner join. |
| Limit grouped results without resolving ties | Rank by the aggregate in the requested direction, then by every grouping column ascending. Bind the requested limit. |
| Compare a period's actual to its target | Return actual, target, `ROUND(100.0 * actual / target, 2)` and `actual >= target`. Guard division by zero and return null for the percentage and outcome when the target is zero or missing. |
| Calculate a balance as of a date | Compute `GREATEST(baseAmount - COALESCE(SUM(eventAmount), 0), 0)`. Reject extra event filters from the model. Keep catalog event predicates in the left join and group by the base key, amount and projected fields. Grouping by individual events would split the balance. |

The executor binds `app.role`, `app.tenant`, `app.subject` and `app.unit` with transaction-local settings. An unused subject or unit becomes an empty setting. A role mismatch or a writable transaction prevents the scope-binding check from succeeding. Catalog publication, optional category sampling and the answer query each have separate transaction boundaries. No transaction spans a call to the model.

**SQL repair budget is zero.** A rejected candidate stops execution. The application never asks the model to repair SQL.

### What the scores measure

[QuestionEvidence](../src/main/java/com/example/texttosql/service/question/QuestionEvidence.java) compares the screened wording with the proposed interpretation, including on a cache hit. A contradictory calendar interval or ranking invalidates the plan. If a requested period is missing, the service can ask for clarification. A single day such as “yesterday” in UTC must match a date equality or a range from that day up to the next day, exclusive. A guessed meaning for a declared ambiguous term or a conflict between a count and a sum can trigger clarification before compilation. Permissions, SQL validation and these decisions take precedence over scoring.

[AnswerBuilder](../src/main/java/com/example/texttosql/service/question/AnswerBuilder.java) computes diagnostic scores once the outcome is known. Confidence gives half its weight to wording evidence and half to verified processing. Relevance gives the greatest weight to the metric and reduces the score when a calculation or rows are missing.

| Score for a completed answer | Weighted formula |
|---|---|
| Confidence | `0.35 × metricEvidence + 0.15 × periodEvidence + 0.15 × metadata + 0.20 × validatedSql + 0.15 × execution` |
| Relevance | `0.35 × metric + 0.20 × grouping + 0.25 × filtersAndPeriod + 0.20 × coverage` |

| Evidence | Factors and reason codes |
|---|---|
| Metric | A literal match for the selected term or a catalog synonym gives both metric factors 1 and `CATALOG_TERM_MATCH`. A detail request uses the table and its synonyms. An inferred term gives confidence factor 0.6 and relevance factor 0.8, with `INFERRED_TERM`. |
| Period and filters | No requested or planned period, a verified calendar interval or day, or a matching ISO as-of date gives 1 and `PERIOD_CHECKED_OR_ABSENT`. Inferred periods, including date filters without independent wording evidence, give confidence factor 0.7 and relevance factor 0.8, with `INFERRED_PERIOD`. SQL predicates must match the plan. The factor cannot detect every filter omitted from the interpretation. |
| Grouping | No grouping or every group column named gives 1. Otherwise `INFERRED_GROUPING` gives 0.8. The comparison accepts spaces in place of underscores and ignores case. |
| Successful checks | `METADATA_VERIFIED`, `SQL_APPROVED` and `QUERY_COMPLETED` each give the corresponding factor 1. |
| Coverage | An unavailable calculation gives 0 and `CALCULATION_UNAVAILABLE`. Otherwise truncation gives 0.25 and `ROW_LIMIT`. A complete result gives 1 with `EMPTY_RESULT` or `REQUEST_MATCHED`. A verified empty result can fully answer the question. |

Scores round to two decimals. `HIGH` starts at 0.90 so an inferred metric alone moves confidence down one band. `MEDIUM` starts at 0.75 to identify usable answers that need closer inspection, including the [one-row limit](additional-scenarios.json) with relevance 0.85. Lower scores are `LOW`. The [Top 2 example](example-response.json) scores 0.86 for confidence and 0.89 for relevance because the metric and grouping are inferred. These thresholds are display conventions. The [calibration plan](TRADE-OFFS.md#how-to-evaluate-a-live-model) requires independent questions before interpreting any score as a probability.

When no approved result is available, both scores use `completeAnswer=0` and the decision code. “How are we doing?” lacks a metric, so the app [asked for clarification](observed-results.json) with both scores at 0.30 and `executed=false`. A rejection or error scores zero. An execution error can still have `executed=true` if the database was contacted for the answer.

## Plan reuse and concurrency

QueryPlanCache retains validated intents in bounded, caller-specific memory. Successful reports alone populate it. The cache holds neither SQL nor result rows.

Follow-ups add the private conversation partition and the previous intent to the cache boundary. Exact and validated intent matches remain eligible within that context. A fragment such as “What about February?” skips semantic lookup and embedding generation. The rotating ID stays outside model prompts. The conversation store and plan cache have independent limits and lifetimes.

| Lookup order | Required evidence | Chat stages skipped |
|---|---|---|
| `EXACT` | Same partition and normalized question | Interpretation |
| `SEMANTIC` | [MetricMention](../src/main/java/com/example/texttosql/cache/MetricMention.java) checks metric and qualifier compatibility. The cache rejects competing intents. [SemanticMatcher](../src/main/java/com/example/texttosql/cache/SemanticMatcher.java) requires cosine similarity of at least 0.86 by default. | Interpretation |
| `INTENT` | A fresh, validated interpretation matches every field of a stored intent. `CALCULATE` is excluded from this index. | None |
| `NONE` | No safe match | None |

Concurrent identical misses share a `CompletableFuture`. Waiters allow up to 70 seconds. Each caller rechecks the plan and SQL. The owner publishes a plan only after successful execution. A failed replay evicts entries sharing that plan. Cache locks protect both indexes while provider and database calls run outside the lock.

## Live model failure handling

[LiveModelConfig](../src/main/java/com/example/texttosql/config/LiveModelConfig.java) selects one live backend. [NativeProvider](../src/main/java/com/example/texttosql/ai/NativeProvider.java) creates the selected Spring AI model and supplies provider-specific discovery and JSON options. Existing compatible endpoints retain SpringAiIntentModel. Offline mode skips the live configuration.

[NativeIntentModel](../src/main/java/com/example/texttosql/ai/NativeIntentModel.java) opens a request-scoped metadata session. The SDK sees tool descriptions. Java checks each requested function before dispatching to MCP. Search results narrow the next request to getMetadata. Only the authorized details and header reach the final ChatClient prompt. Strict parsing and MetadataTurn evidence checks precede the shared intent validator and local jOOQ compiler.

[ProviderHttp](../src/main/java/com/example/texttosql/ai/ProviderHttp.java) wraps each outbound call with the same Spring Cloud circuit breaker, deadline, redirect prohibition and bounded response reader. The native adapters route SDK requests through this boundary. GeminiFallback accepts only distinct Gemini model IDs. On an eligible timeout or temporary server error, ProviderHttp changes only the model segment on the next retry within the same circuit. Retry state is scoped to one HTTP exchange. Both models use the fixed v1beta endpoint and pass through identical MCP and intent checks. Exhausting retries stops the request without switching providers.

- [Default settings](../src/main/resources/application.properties) allow 10 seconds per attempt and one retry after 1 second for recognized network failures, timeouts or HTTP 408, 429, 500, 502, 503 and 504. A stalled stage can take about 21 seconds.
- Exhausted retries open the circuit for 30 seconds. During that interval new chat calls fail immediately. The next call after the pause tests recovery. Invalid credentials and malformed replies receive no retry.
- Local matching is the default. Optional remote embeddings have their own three-second deadline. Failure skips semantic reuse. [OfflineSqlModel](../src/main/java/com/example/texttosql/demo/OfflineSqlModel.java) replays matching fixtures only in offline mode.

[Open the live LLM failure sequence as an SVG](diagrams/llm-recovery.svg)

The same sequence applies to each interpretation request. It shows a provider outage followed by recovery using the default settings. A successful retry returns the completion immediately. The retry never restarts the question, repeats a category lookup or executes SQL.

```mermaid
sequenceDiagram
    participant S as QuestionService
    participant M as Spring AI ChatClient
    participant B as Circuit breaker
    participant L as LLM provider
    S->>M: Interpret the question
    M->>B: Run this HTTP request
    B->>L: Attempt 1 with 10 s timeout
    L--xB: Timeout or transient error
    B->>B: Wait 1 s
    B->>L: Retry the same prompt once, 10 s timeout
    alt Retry succeeds
        L-->>B: Completion
        B-->>M: Response
        M-->>S: Resume at the failed stage
    else Retry also fails transiently
        L--xB: Timeout or transient error
        B->>B: Open circuit for 30 s
        B-->>M: Provider unavailable
        M-->>S: Model unavailable
        S->>S: Return 502 MODEL_ERROR without answer SQL
        opt Another chat request during the pause
            S->>M: Interpret the question
            M->>B: Check shared circuit
            B-->>M: Fail immediately without contacting the LLM
            M-->>S: Model unavailable
            S->>S: Return 502 MODEL_ERROR
        end
        Note over S,L: After the pause, the next request that needs chat tests recovery.
        S->>M: New request
        M->>B: Run this HTTP request
        B->>L: Try the provider again
        L-->>B: Successful completion
        B->>B: Close circuit
        B-->>M: Response
        M-->>S: Continue with the new request
    end
```

Exact and eligible semantic hits can still complete during the pause. An intent lookup requires a fresh interpretation, so it cannot bypass an open circuit on its own. A failed recovery attempt that exhausts retries starts another pause.

## Failure contracts

[ApiErrors](../src/main/java/com/example/texttosql/exception/ApiErrors.java) returns `ErrorBody` for catalog and request errors. Inside the question pipeline, [Decision](../src/main/java/com/example/texttosql/exception/Decision.java) supplies a safe reason code. A stopped `QuestionResponse` withholds input, SQL and result rows. The `execution.executed` flag records an attempted answer query, independently of earlier sampling. Clients should inspect `status` even on HTTP 200.

| HTTP | Representative codes and causes |
|---|---|
| 200 | `CLARIFICATION_REQUIRED` asks the user to resolve ambiguity. `OK` indicates a completed answer. |
| 400 / 413 / 415 | `INVALID_JSON`, `MISSING_FIELDS` or `BAD_QUESTION` / `TOO_LARGE` / `UNSUPPORTED_MEDIA_TYPE` |
| 401 / 403 | `UNAUTHENTICATED` or `INVALID_CREDENTIALS` / `FORBIDDEN` for denied scope, permissions or protected input |
| 404 / 409 | `LOGIN_NOT_FOUND` or `LOGIN_EXISTS` for account management. Admin read with `NO_ACTIVE_VERSION` / duplicate or stale `VERSION_CONFLICT`, question with `NO_ACTIVE_CATALOG`, or an unavailable follow-up with `CONVERSATION_UNAVAILABLE` |
| 422 | `INVALID_ACCOUNT`, `INVALID_CATALOG`, `UNSAFE`, `UNSUPPORTED`, `CONTEXT_TOO_LARGE`, `INVALID_INTENT`, `UNAPPROVED_SQL` or `QUERY_TOO_EXPENSIVE` |
| 429 | `QUERY_BUSY` or `QUERY_RATE_LIMIT` |
| 500 / 502 | `INTERNAL_ERROR` / `MODEL_ERROR` for unusable output, exhausted attempts or an open circuit |
| 503 | `PLAN_UNAVAILABLE`, `QUERY_GATEWAY_UNAVAILABLE`, `MODEL_NOT_CONFIGURED`, `PLAN_WAIT_INTERRUPTED`, registry or identity `DATABASE_UNAVAILABLE` or question `DATABASE_ERROR` |

## Trace one request

With synthetic banking v1 and the `employee` login, send the following JSON to `POST /api/questions`.

```json
{"domainId":"banking","question":"Top 2 loan types by principal in January 2026"}
```

The approved query uses the `loan_value` definition to sum principal by loan type. It includes disbursements on or after January 1 and before February 1, 2026. The [recorded response](example-response.json) returns `HOME 800000` and `PERSONAL 100000`. The [repeat](cache-hit-response.json) shows `cacheType=EXACT`, `modelCalls=0`, `sqlValidated=true` and `executed=true`. The counter measures logical stages, including local replay, so it cannot measure provider charges.

See [LiveQuestionPipelineTest](../src/test/java/com/example/texttosql/service/question/LiveQuestionPipelineTest.java) for a scripted live provider, [QueryGuardTest](../src/test/java/com/example/texttosql/service/question/QueryGuardTest.java) for SQL rejection cases and [LiveModelTest](../src/test/java/com/example/texttosql/config/LiveModelTest.java) for outage and recovery checks.
