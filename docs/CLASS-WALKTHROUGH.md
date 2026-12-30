# Text to SQL v2.11 walkthrough

[Windows, Linux and macOS setup](SETUP.md) · [High-level design](HLD.md) · [Low-level design](LLD.md)

Follow a librarian's question from sign-in to the rows PostgreSQL returns. For a repeatable first run, use **Run Demo.command** in the separate Mac bundle or set `MODEL_MODE=offline` in Docker. Sign in as **admin**, publish [library-v1.json](../samples/library-v1.json) if it is not already active, sign out and sign in as **librarian**.

> How many open checkouts in January 2026?

The answer is **3** with the original [sample data](../db/init/07-library.sql). Other sites have similar records. As you follow the code, look for where the application learns which site the librarian may see and where PostgreSQL enforces it.

## Where to find the code

Version 2.9 groups classes by responsibility. Open [`com.example.texttosql`](../src/main/java/com/example/texttosql) in your IDE. To trace a question, start in [QuestionController](../src/main/java/com/example/texttosql/controller/QuestionController.java) and follow the call to [QuestionService](../src/main/java/com/example/texttosql/service/question/QuestionService.java).

| Package | What you’ll find there |
|---|---|
| `mcp` | [MetadataMcp](../src/main/java/com/example/texttosql/mcp/MetadataMcp.java) handles JSON-RPC discovery and tool requests. [CatalogSlice](../src/main/java/com/example/texttosql/mcp/CatalogSlice.java) selects authorized metadata. |
| `controller` | Five REST controllers handle scoped logins, domain uploads, questions, account overviews and sessions. |
| `web` | `RequestTrace` gives each HTTP request an ID you can follow in the logs. |
| `service` | `AccountService` validates new question logins and handles password resets and status changes. |
| `service.catalog` | `CatalogService` coordinates the checks and saves a new catalog version. |
| `service.question` | `QuestionService` and `OverviewService` prepare answers. `SqlGuard` checks SQL before `SafeQueryExecutor` can run it. |
| `entity` | [DomainCatalog](../src/main/java/com/example/texttosql/entity/DomainCatalog.java) is a Java record stored as PostgreSQL JSONB through JDBC. This keeps each uploaded schema in metadata, so adding a domain requires no new Java entity classes. |
| `repository` | `IdentityStore` uses its own connection pool for credentials. `JdbcCatalogStore` reads and writes catalog versions. `SchemaInspector` checks the actual database schema. |
| `dto` and `dto.ai` | Data transfer objects carry information between components. Compare the user's [QuestionRequest](../src/main/java/com/example/texttosql/dto/QuestionRequest.java) with the model's [QueryIntent](../src/main/java/com/example/texttosql/dto/ai/QueryIntent.java). |
| `validation` | Checks catalog structure and business rules. `QuestionText` recognizes months and literals shared by the cache and intent checks. |
| `security` | Resolves each user’s role and row access, and checks what a publisher may expose. |
| `ai` and `cache` | `ai` calls the models. `cache` checks whether a validated query plan can be reused. |
| `exception` | Holds application exceptions and `ApiErrors`, which translates failures into HTTP responses. |
| `config` | Configures Spring Security, JSON parsing and the live model clients. |
| `demo` | Can publish bundled catalogs at startup. Offline mode also replays recorded model responses. |

[ApprovedQuery](../src/main/java/com/example/texttosql/service/question/ApprovedQuery.java) has no `public` modifier. Only classes in `service.question` can construct it, so a controller cannot turn arbitrary SQL into an approved query. The request and response records now live in `dto`, so a service can return a typed response without importing the controller.

## 1. Start Spring and identify the user

[PlatformApplication](../src/main/java/com/example/texttosql/PlatformApplication.java) runs Spring Boot. Spring discovers components in its package and subpackages and supplies constructor arguments such as `QuestionService` to `QuestionController`. [JsonConfig](../src/main/java/com/example/texttosql/config/JsonConfig.java) defines `strictCatalogJson()` to reject duplicate keys, unknown fields, extra JSON and unexpected type conversions.

When enabled, [DemoCatalogs](../src/main/java/com/example/texttosql/demo/DemoCatalogs.java) runs after Spring creates the beans. Its `ApplicationRunner.run` uses the normal publication service for missing [demo catalogs](../config/demo-catalogs.json). Banking and travel are listed. Library is left for the admin to publish.

1. [login.js](../src/main/resources/static/login.js) calls `GET /api/session` for a CSRF token. [SecurityConfig](../src/main/java/com/example/texttosql/config/SecurityConfig.java) handles `POST /login`, verifies the password with BCrypt and changes the session ID. Command-line clients can use stateless HTTP Basic.
2. [SessionController](../src/main/java/com/example/texttosql/controller/SessionController.java) returns [SessionInfo](../src/main/java/com/example/texttosql/dto/SessionInfo.java) with the role, home page and a fresh token. Admins manage catalogs. Users with the `ASK` authority see the question workspace.
3. [QuestionUsers](../src/main/java/com/example/texttosql/security/QuestionUsers.java) implements Spring's `UserDetailsService`. At login it obtains a BCrypt hash, role, scope and revision through [IdentityDirectory](../src/main/java/com/example/texttosql/security/IdentityDirectory.java). [IdentityStore](../src/main/java/com/example/texttosql/repository/IdentityStore.java) implements that interface with PostgreSQL. The librarian's tenant is network 9 and the unit is site 31.
4. [SessionRevisionFilter](../src/main/java/com/example/texttosql/security/SessionRevisionFilter.java) checks the saved revision and target before permitting authenticated browser requests. CSRF-protected sign-out clears the session locally and skips this database check. The query controllers use the verified principal. They accept no role or scope overrides.
5. In **Manage logins**, [AccountController](../src/main/java/com/example/texttosql/controller/AccountController.java) and [AccountService](../src/main/java/com/example/texttosql/service/AccountService.java) handle live provisioning, revocation and password resets. See [the login walkthrough](AUTHENTICATION.md).

**Banking logins.** Customers see their own loans and accounts, including joint accounts they hold. Employees see aggregates for their assigned branch. [OverviewController](../src/main/java/com/example/texttosql/controller/OverviewController.java) accepts no parameters at `GET /api/questions/overview`. [OverviewService](../src/main/java/com/example/texttosql/service/question/OverviewService.java) checks [predefined reports](../src/main/resources/overviews.json) against the active catalog and role, then runs them without a model call. A catalog without matching reports gets HTTP 204 and keeps the question workspace.

## 2. Publish the library catalog

Click **Choose file** and review the preview. Only **Publish catalog** sends the JSON to `POST /api/domains`. Publishing makes no model call. The [library tables and row policies](../db/init/07-library.sql), operator approvals and login must already exist.

| Class | Responsibility |
|---|---|
| [DomainController](../src/main/java/com/example/texttosql/controller/DomainController.java) | Limits the body to 1 MiB, reads a `DomainCatalog` record and takes the publisher name from the authenticated principal. |
| [CatalogService](../src/main/java/com/example/texttosql/service/catalog/CatalogService.java) | Coordinates authorization, validation, physical schema inspection and publication in that order. |
| [SourcePolicy](../src/main/java/com/example/texttosql/security/SourcePolicy.java) | Checks the publisher and bounds the schema, columns, sensitivity, roles, grants and row limit using [operator approvals](../config/approvals.json). |
| [CatalogValidator](../src/main/java/com/example/texttosql/validation/CatalogValidator.java) and [RuleValidator](../src/main/java/com/example/texttosql/validation/RuleValidator.java) | Check references, keys, relationships, access paths, definitions and dependencies. |
| [SchemaInspector](../src/main/java/com/example/texttosql/repository/SchemaInspector.java) | Compares the uploaded metadata with PostgreSQL column types, nullability, primary keys and ordered foreign keys. |
| [JdbcCatalogStore](../src/main/java/com/example/texttosql/repository/JdbcCatalogStore.java) | Writes JSONB to `platform.domain_versions` and updates `platform.active_domains` in one transaction. A duplicate or older version rolls back. |

The checkout-to-book relationship needs **network_id, site_id and book_no** together. A book number can repeat across sites. A successful upload returns HTTP 201 and a [Publication](../src/main/java/com/example/texttosql/dto/Publication.java). [ApiErrors](../src/main/java/com/example/texttosql/exception/ApiErrors.java) maps catalog failures to [ErrorBody](../src/main/java/com/example/texttosql/dto/ErrorBody.java) with a request ID. See [admin onboarding](ADMIN-ONBOARDING.md) for the transaction and validation details.

## 3. Build the question and its permitted context

After switching to **librarian**, `GET /api/questions/context` returns [QuestionContext](../src/main/java/com/example/texttosql/dto/QuestionContext.java) with the domain, version, mode and examples. Submitting the first question sends just two fields to `POST /api/questions`.

```json
{"domainId":"library","question":"How many open checkouts in January 2026?"}
```

1. `QuestionController.ask` decodes the body into `QuestionRequest`. It passes the authenticated scope and the ID from [RequestTrace](../src/main/java/com/example/texttosql/web/RequestTrace.java) separately to `QuestionService.ask`. The JSON cannot select another user's scope.
2. The service verifies the domain. [QuestionResolver](../src/main/java/com/example/texttosql/service/question/QuestionResolver.java) normalizes the text and screens for unsafe instructions and likely private identifiers. The service loads one active catalog version and checks its rules, approvals, restricted identifiers and physical schema.
3. [ModelContext](../src/main/java/com/example/texttosql/service/question/ModelContext.java) first builds the complete role-visible catalog locally for validation, cache matching and tool access. The librarian can see both `books` and `checkouts` and distinguish `open_checkouts` from `completed_returns`. The view includes declared categories without sampling business rows. Restricted primary and join keys are marked `joinOnly`. The resolver adds today's UTC date. [DraftInput](../src/main/java/com/example/texttosql/dto/ai/DraftInput.java) carries the question, this JSON context and the attempt label. No passwords, internal scope IDs or answer rows are added.

## 4. Check for a reusable plan

The cache stores validated intent, keyed by the normalized request and security context. Each hit still requires a fresh database read.

| Lookup order | What must match | Chat stages skipped |
|---|---|---|
| `EXACT` | The normalized question in the same scope and context | Interpretation |
| `SEMANTIC` | An eligible metric synonym or equivalent month spelling, with other wording and qualifiers preserved, plus sufficient vector similarity | Interpretation |
| `INTENT` | A fresh interpretation matched a validated intent. | 1 |

[MetricMention](../src/main/java/com/example/texttosql/cache/MetricMention.java) checks the wording before [SemanticMatcher](../src/main/java/com/example/texttosql/cache/SemanticMatcher.java) compares vectors. The default local matcher combines catalog terms with the original words and requires cosine similarity of at least 0.86. A configured remote embedding service can receive the screened question in live mode. If embedding fails, interpretation and intent lookup can still proceed. The cache stores no result rows. Every hit goes through the guards and a fresh database read.

## 5. Interpret the question

LiveModelConfig creates the Spring AI transport and intent adapter. Offline mode supplies recorded intents.

If the exact and semantic lookups both miss, [SpringAiIntentModel](../src/main/java/com/example/texttosql/ai/SpringAiIntentModel.java) asks what the user means. In offline mode [OfflineSqlModel](../src/main/java/com/example/texttosql/demo/OfflineSqlModel.java) looks up [recordings](../src/main/resources/recordings.json) by sample catalog, role and question. The recorded interpretation for this example follows.

```json
{
  "status": "RESOLVED",
  "operation": "COUNT",
  "table": "checkouts",
  "metric": "open_checkouts",
  "from": "2026-01-01",
  "until": "2026-02-01"
}
```

Only `RESOLVED` continues. [Decision](../src/main/java/com/example/texttosql/exception/Decision.java) distinguishes clarification, unsupported requests, forbidden access and unsafe input. Each stops before the answer query. For example, “How many deposits in January 2026?” can return `CLARIFICATION_REQUIRED` for a banking employee. The question could refer to transactions or new accounts.

[QueryPlan](../src/main/java/com/example/texttosql/service/question/QueryPlan.java) checks the proposed or cached interpretation against the role and metadata. The `open_checkouts` definition supplies the required `OPEN` status and chooses `checked_out_on` as the date column.

[QuestionEvidence](../src/main/java/com/example/texttosql/service/question/QuestionEvidence.java) compares the plan with the current question. January must include January 1 and exclude February 1. A conflicting month, explicit ISO cutoff or numbered top or bottom ranking produces `INVALID_INTENT`. An omitted single day, a missing category on the main detail table, a missing aggregate category on the main or related tables, a missing named grouping, a conflicting metric or unresolved catalog ambiguity can trigger clarification. This also protects against a model guessing one meaning of “deposits”. After these checks, a freshly interpreted question can match a stored intent before local compilation.

## 6. Compile SQL and handle a slow model

The host passes a validated intent into QueryMcp. [JooqReportBuilder](../src/main/java/com/example/texttosql/service/question/JooqReportBuilder.java) renders one parameterized SELECT from catalog identifiers, composite keys, approved expressions and typed bindings. SqlGuard checks the full syntax tree before JDBC can run it.

jOOQ needs no connection here. It renders query parts. SafeQueryExecutor owns the connection and execution.

**What happens during an outage?** [GeminiFallback](../src/main/java/com/example/texttosql/ai/GeminiFallback.java) can route the existing retry to a second Gemini model. It changes the model ID and preserves the same scoped prompt and security checks. Interpretation uses the Spring Cloud circuit breaker in `LiveModelConfig`. [ProviderHttp](../src/main/java/com/example/texttosql/ai/ProviderHttp.java) wraps just the outbound chat HTTP request in `breaker.run(...)`. By default each attempt has 10 seconds, including the response body. A timeout, recognized network failure or HTTP 408, 429, 500, 502, 503 or 504 gets one retry after 1 second. A retry repeats only the failed interpretation request. Authentication errors and malformed completions get no retry.

When retries run out, the breaker pauses new chat calls for 30 seconds. Calls blocked during the pause return `502 MODEL_ERROR`. The next call after the pause tests recovery. There is no automatic switch to recordings. Cache lookups, embeddings, SQL checks and database execution remain outside the circuit.

A SqlCandidate contains SQL and typed bindings for independent verification. The following is an equivalent example.

```sql
SELECT COUNT(*) AS total
FROM library.checkouts x
WHERE x.status = :p0
  AND x.checked_out_on >= :p1
  AND x.checked_out_on < :p2
```

## 7. Check the compiled query independently

The [private query MCP](QUERY-MCP.md) receives a typed job from the host. It admits the operation, rechecks the role and calls the same SQL builder for fresh and cached intents. Set breakpoints in `QueryMcp.dispatch`, `SqlGuard.check` and `QueryCostGuard.verify`.

The compiler binds `p0` to the text `OPEN` and `p1` and `p2` to the dates `2026-01-01` and `2026-02-01`. [SqlGuard](../src/main/java/com/example/texttosql/service/question/SqlGuard.java) uses JSqlParser to require a single supported `SELECT` and checks tables, complete join keys, predicates and bindings against the plan. [ProjectionGuard](../src/main/java/com/example/texttosql/service/question/ProjectionGuard.java) checks the selected expressions and grouping. A missing status filter causes `422 UNAPPROVED_SQL`. Only an approved candidate becomes an `ApprovedQuery`.

## 8. Execute and explain

[SafeQueryExecutor](../src/main/java/com/example/texttosql/service/question/SafeQueryExecutor.java) uses a dedicated `question_reader` connection and a read-only transaction. It binds the authenticated scope for this transaction and verifies row security on the queried tables and their access paths. It checks PostgreSQL plan estimates before executing the report. It applies a two-second statement timeout and the smaller of the catalog limit and 200 rows. PostgreSQL policies restrict this user to network 9 and site 31. The model never needs to supply those values.

[AnswerBuilder](../src/main/java/com/example/texttosql/service/question/AnswerBuilder.java) builds the summary from [QueryResult](../src/main/java/com/example/texttosql/dto/QueryResult.java). Here `result.rows` is `[[3]]`. The query returned **one row** containing a count of **three checkouts**. [QuestionResponse](../src/main/java/com/example/texttosql/dto/QuestionResponse.java) also includes the interpretation, SQL, parameters, rationale, warnings and request ID. No third model call is needed.

Confidence combines metric and period evidence with metadata, SQL and execution checks. Relevance considers metric, grouping, period and result coverage. The direct phrase “open checkouts” gives stronger wording evidence than a paraphrase inferred by the model. The scores are recalculated for the current question even when SQL is reused. Neither score proves the interpretation is correct.

## 9. Refine the previous report

On the library count, choose **Ask a follow-up** and ask **Break that down by channel.** This produces DESK 2 and KIOSK 1 for the same site and January period. To see a new join, ask the original count again and follow up with **Break that down by genre.** The app joins `checkouts` to `books` and returns HISTORY 2 and SCIENCE 1. [Compare the banking example](LLD.md#how-a-follow-up-adds-a-join).

1. [QuestionController](../src/main/java/com/example/texttosql/controller/QuestionController.java) receives the question, domain ID and opaque `conversationId`. Authentication supplies the user and browser session independently.
2. [ConversationMemory](../src/main/java/com/example/texttosql/cache/ConversationMemory.java) checks the owner, catalog and expiry. A turn reserves the ID so two concurrent requests cannot advance the same conversation.
3. [QuestionService](../src/main/java/com/example/texttosql/service/question/QuestionService.java) revalidates the saved intent. [QuestionResolver](../src/main/java/com/example/texttosql/service/question/QuestionResolver.java) includes it in the first live prompt. Offline fixtures match the prior intent and role at the interpretation stage.
4. [FollowUpGuard](../src/main/java/com/example/texttosql/service/question/FollowUpGuard.java) verifies that the new grouping is authorized and grounded in the question. The new intent must preserve the original metric and date range. The usual SQL and database checks still run on cache hits.
5. A successful turn stores the complete updated intent and replaces the opaque ID. Failure releases the reservation without saving the rejected proposal. The next refinement can refer to the latest successful grouping.

## Trace it yourself

With a fresh offline app, the original library v1 data and default cache settings, ask these in order. Inspect `execution.cacheType`, `execution.modelCalls` and `result.rows` in the browser's Network tab.

| Question | Cache type | Model stages | Count |
|---|---|---:|---:|
| How many open checkouts in January 2026? | `NONE` | 1 | 3 |
| Repeat the same question | `EXACT` | 0 | 3 |
| How many unreturned books in January 2026? | `SEMANTIC` | 0 | 3 |
| How many books checked out in January 2026 are still on loan? | `INTENT` | 1 | 3 |

The stage count includes offline replay. A blocked live stage can send zero HTTP requests, and a retried stage can send two. `execution.embeddingCalls` counts remote embeddings separately.

Set breakpoints at `QuestionService.ask`, `ModelContext.build`, `QueryPlanCache.lookup`, `QueryPlan.validate`, `QuestionEvidence.assess`, `SqlGuard.check` and `SafeQueryExecutor.execute`. On the first question, compare the two contexts. On the repeat, watch the app skip the model and still check the wording and SQL before executing. Match the response's `X-Request-Id` to the logs. For a controlled live trace, see [LiveQuestionPipelineTest](../src/test/java/com/example/texttosql/service/question/LiveQuestionPipelineTest.java) and the [joined query walkthrough](QUESTION-FLOW.md).
