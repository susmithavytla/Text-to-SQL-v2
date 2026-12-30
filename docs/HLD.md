# High-level design · Text to SQL v2.11

[Windows, Linux and macOS setup](SETUP.md) · [Implementation design](LLD.md) · [Trade-offs and omissions](TRADE-OFFS.md) · [Code walkthrough](CLASS-WALKTHROUGH.md) · [Verification](VERIFICATION.md)

## What the system must do

An administrator publishes the meaning and access rules of an existing PostgreSQL schema. A signed-in user asks a question in ordinary language. The application either returns an authorized result with the SQL and an explanation, asks for clarification, or stops with a safe reason.

Consider **“How many loans did we issue in January 2026?”** The same question returns **4** for branch 10 and **1** for branch 20 with the banking v1 fixtures. Publishing v2 changes the branch 10 count to **3** because the new definition excludes card loans. The login controls the rows. The active catalog controls what counts as an issued loan. The model proposes an intent and jOOQ renders SQL. Java and PostgreSQL enforce the rules.

With **Ask a follow-up**, the user can ask **“What about February?”** and then **“Break that down by loan type.”** The second answer counts February 2026 disbursements. The third groups those same February disbursements by type. Each turn reads current rows. A regular question starts fresh.

## System boundaries

The browser UI, REST endpoints, Spring AI clients, validation, conversation memory, plan cache and answer builder run in one Spring Boot application. PostgreSQL stores identities, the registry and business data in separate schemas. A live deployment selects a single Spring AI chat model at startup using LLM_PROVIDER. Remote embeddings are optional.

[Open the architecture diagram as an SVG](diagrams/architecture.svg)

```mermaid
flowchart TB
    Client["Browser or API client"] --> Auth["Spring Security<br/>Login and role scope"]
    App["External app"] -->|Optional POST /api/mcp| Auth
    Auth -->|ASK only| Tool["Report MCP adapter"]
    Tool -->|Question| Ask
    Tool -->|Versioned intent and question| Guard
    Auth <-->|Sign-in and session checks| Identities[("PostgreSQL identity store<br/>Role, scope, hash and revision")]
    Auth -->|Admin| Accounts["Account service<br/>Verify role and target"]
    Accounts -->|Create, disable or reset| Identities
    Auth -->|Admin| Publish["Catalog service<br/>Verify policy and schema"]
    Auth -->|Question user| Ask["Question service<br/>Select context by role and plan"]
    Publish -->|Publish atomically| Registry[("PostgreSQL registry<br/>Versions and active ID")]
    Registry -->|Active catalog| Ask
    Ask <-->|Check and advance| Memory["Conversation memory<br/>Last validated intent<br/>One writer per conversation"]
    Ask <-->|Exact, semantic, intent| Cache["In-memory plan cache<br/>Validated intent only<br/>Follow-ups skip similarity"]
    Ask <-->|When needed| Model["Spring AI ChatClient<br/>Discover metadata on demand<br/>Return intent only"]
    Model <-->|Tool requests and scoped results| MCP["Embedded MCP server<br/>searchMetadata and getMetadata"]
    Ask -->|Role-filtered catalog snapshot| MCP
    Model <-->|Live chat only| Breaker["Shared circuit breaker<br/>10 s timeout per attempt<br/>1 retry after 1 s<br/>Open for 30 s if both fail"]
    Breaker <-->|HTTP| LLM["OpenAI, Gemini, Ollama<br/>or compatible endpoint"]
    Ask --> Guard["Java validation<br/>Permissions and intent<br/>Wording and follow-up"]
    Guard -->|Validated intent| Host["Private query MCP<br/>Admission, jOOQ and SqlGuard"]
    Host --> Reader["Read-only executor<br/>Role and row security"]
    Reader --> Plan["EXPLAIN JSON<br/>Cost, rows, joins, depth and nodes"]
    Plan -->|Over budget| Stop["Stop before answer SQL"]
    Plan <-->|Approved reads only| Data[("PostgreSQL data<br/>Banking, travel or library")]
    Reader --> Answer["Answer builder<br/>Rows, SQL and explanation"]
    classDef app fill:#edf4ff,stroke:#356ba7,color:#102f54
    classDef db fill:#e2f5ee,stroke:#24775a,color:#174e3d
    classDef external fill:#fff2de,stroke:#996515,color:#624117
    classDef resilience fill:#f3ecff,stroke:#7450a3,stroke-width:2px,color:#432765
    class Auth,Accounts,Publish,Ask,Guard,Reader,Answer,Memory,MCP,Host,Plan app
    class Registry,Data,Identities db
    class Client,Cache,Model,LLM external
    class Breaker resilience
```

**Conversation scope.** A successful answer can return an opaque `conversationId`. The caller sends it only to refine that report. The server checks the login scope, browser session and full active catalog before reusing the previous intent. A successful refinement replaces the ID and the saved intent. Changing the metric or removing a filter requires a new question. See [the turn lifecycle](LLD.md#structured-conversation-memory).

**Cache scope.** Exact, semantic and intent lookups share one in-memory plan cache. A plan can be reused only for the same authenticated user, account revision, role, tenant, customer or unit, domain and catalog version, with matching context and model mode. Follow-ups further isolate exact and intent matches by conversation and previous intent. They skip similarity matching and embeddings. Every hit still goes through SQL validation and a fresh database read.

**Live LLM calls.** The [Gemini example](../config/gemini.env.example) sets a 60-second timeout and uses Flash Lite on an eligible retry. The default circuit settings below apply when these overrides are absent. All live interpretation rounds share one Spring Cloud circuit breaker. The diagram shows the [default settings](../README.md#live-model-timeouts-and-retries). Only the failed HTTP request is retried on a transient error. While the circuit is open, new chat calls fail immediately. The next call after the pause tests recovery. Cache lookups, embeddings, SQL validation and database execution stay outside the breaker.

The database symbols represent separate schemas in one PostgreSQL database. The optional [external tool](REPORT-TOOL.md) accepts proposals under the authenticated identity. Both paths converge at the same internal query gateway.

## Who owns each decision?

| Actor | Can do | Boundary |
|---|---|---|
| Deployment operator | Provision schemas, grants, row policies, approved data sources and valid scope targets | Trusted configuration loads at startup. The upload API cannot change these settings. |
| Administrator | Provision question logins, reset passwords, disable accounts and publish approved catalogs | The publisher must be authorized for that domain. The admin login has no question workspace. |
| Customer | Ask about permitted personal accounts, borrowing and payments | A joint account is visible through membership. Another holder’s loans and cards stay private. |
| Employee | Ask for approved aggregates and targets | The authenticated branch limits the rows and the catalog limits grouping and projection. |
| Traveler or librarian | Use the same question endpoint for another schema | The login fixes the domain and the traveler or site scope. |
| Model provider | Propose structured intent using permitted context | Only metadata tools are available during interpretation. |

[Database-backed sign-in](AUTHENTICATION.md) uses a dedicated `identity_service` connection. Each login stores a role and, for a question user, one tenant and a subject or unit. The administrator can assign an approved role to an existing target at runtime. Password resets and status changes invalidate previous sessions, conversation handles and plan-cache entries on the next request. Authorization stays separate from model output.

## Two workflows

### 1. Publish metadata

1. The operator prepares a schema, data, database permissions, row-level security (RLS), [approval limits](../config/approvals.json) and a scope-target view. The catalog describes a source that already exists.
2. An admin sends a JSON snapshot containing the domain ID and version, tables, keys, relationships, business definitions, sensitivity labels, grants and row limit. The application checks the publisher, validates references, compares permissions with server approvals and inspects the physical schema.
3. The publisher connection inserts the version and updates the active pointer in one transaction. Duplicate or older versions roll back. A successful publication affects the next question. A request already using a snapshot keeps it.
4. To correct an active definition, publish the corrected content with a higher version. The application preserves the [earlier JSONB snapshots](../db/init/01-registry.sql).

**Reusability has a defined scope.** The [library example](../samples/library-v1.json) adds two tables, a composite join and a new metric without Java changes. The same approach covers new domains expressible as detail, count, sum or supported calculations. A new SQL construct, database dialect or calculation shape needs reviewed validator support. A catalog cannot point the server at an arbitrary database. A custom dashboard or offline recording requires separate fixtures.

### 2. Answer a question

1. Resolve scope from the login. Screen the question, load the active catalog and confirm its permissions and physical schema. For a follow-up, reserve the conversation and revalidate the saved intent.
2. Build the role-visible context and try an exact match. Standalone questions can also try a conservative semantic match. On a live miss the first model stage receives [MCP tool descriptions](MCP.md) and, for follow-ups, the previous validated intent. The model requests authorized metadata as needed. It can propose an intent, ask for clarification or decline.
3. Validate every intent, including cached ones, against permissions, joins, dates and required filters. [QuestionEvidence](../src/main/java/com/example/texttosql/service/question/QuestionEvidence.java) compares the plan with explicit wording. For example, a request for the top two groups cannot silently become a bottom-five report. An unresolved catalog term such as “deposits” can still trigger clarification even when the model proposes a single meaning.
4. For a follow-up, check that the new intent preserves the report and its existing restrictions. A user can change the period, add an authorized grouping or narrow the report with a declared category. Unclear changes require clarification.
5. The host passes a validated intent into QueryMcp. [JooqReportBuilder](../src/main/java/com/example/texttosql/service/question/JooqReportBuilder.java) renders one parameterized SELECT from catalog identifiers, composite keys, approved expressions and typed bindings. SqlGuard checks the full syntax tree before JDBC can run it.
6. Independently parse and verify the SQL, including projections, predicates, join keys and typed parameters. Every cache path must pass the same checks. The [private query MCP](QUERY-MCP.md) applies rate and concurrency limits, rebuilds verified clauses and sends approved SQL to the restricted executor for a scoped EXPLAIN check. Only plans within budget proceed.
7. Set the authenticated scope for a read-only transaction, verify that RLS is active and execute against current rows. Java builds the explanation from the approved interpretation and returned cells. The scores reflect wording, validation and result coverage. A successful answer can save its validated intent for the next turn. A user can inspect the SQL, bindings, warnings and request ID.

The banking **overview** follows a separate path. It selects [reviewed reports](../src/main/resources/overviews.json) for a matching catalog and role, validates them and uses the same restricted execution boundary. It needs no chat request. Other catalogs retain the question interface.

### How a follow-up can change the tables

A branch employee starts with **What was the total deposit amount in January 2026?** The reporting query needs only the posted amount and date from `deposits`. PostgreSQL still applies branch-level policies. **Only savings accounts.** adds a condition on `accounts.kind`. The approved `deposits_to_accounts` relationship connects each deposit to one account. The query matches both the bank and account keys and keeps one row per deposit. This avoids multiplying the total for a shared account.

| Turn | Preserved | Changed | Branch 10, banking v1 |
|---|---|---|---:|
| January deposit amount | Signed-in branch | Start with the sum of posted deposits | ₹20,000 |
| Only savings accounts. | Branch, month, metric and posted status | Add the account relationship and SAVINGS filter | ₹15,000 |
| What about February? | Branch, metric, status, join and savings filter | Move to February 2026 | ₹750 |

[See the joined report](joined-follow-up.png) and [follow the validation sequence](LLD.md#how-a-follow-up-adds-a-join). An uploaded library catalog supports the same behavior. **Break that down by genre.** adds `books` to an existing `checkouts` count, using the catalog’s three-column key. No domain-specific Java code selects either path.

A separate three-table report answers **Did we meet our loan target in January 2026?** The branch anchors two left joins to disbursements and targets. Branch 10 reaches 4 of 4 in January. **What about February?** retains the same relationships. The single February disbursement remains visible even though the target is missing. The application returns an unavailable percentage and outcome.

## Banking data model

The banking schema illustrates how the same platform can support both individual ownership and branch reporting. The diagram shows selected relationships in the [banking migration](../db/init/02-banking.sql). Each reference includes `bank_id` so a local identifier cannot link records from two banks.

[Open the banking relationships as an SVG](diagrams/banking.svg)

```mermaid
erDiagram
    branches ||--o{ accounts : manages
    customers ||--o{ account_holders : holds
    accounts ||--o{ account_holders : lists
    accounts ||--o{ deposits : receives
    customers ||--o{ cards : owns
    cards ||--o{ card_payments : receives
    customers ||--o{ loans : borrows
    cards |o--o{ loans : backs
    branches ||--o{ loans : issues
    branches ||--o{ monthly_targets : tracks
    loans ||--o{ installments : schedules
    installments ||--o{ emi_payments : receives
```

- **Accounts and deposits.** `account_holders` connects customers and accounts many-to-many. The balance belongs to one account. Counting incoming deposits through every holder would double-count a joint account. The policy checks membership through `EXISTS`. A fixed deposit account opening and a posted deposit transaction answer different questions.
- **Loans and cards.** `loans.borrower_id` references the customer. Each loan has one borrower. A card loan additionally references a card belonging to that borrower. Each EMI payment applies to a particular `(bank_id, loan_id, emi_no)`. A joint account grants no access to the other holder’s card.
- **Targets.** One target belongs to a bank, branch, month and metric. For branch 10 in January 2026 the v1 fixtures show four issued loans against a target of four. A missing or zero denominator produces a warning and an unavailable rate.

## Data placement and privacy

| Location | Data and lifetime |
|---|---|
| PostgreSQL identity store | The administrator provisions logins through a dedicated service. The publisher and reporting roles cannot access the credential schema. |
| PostgreSQL registry | Immutable catalog history for the application publisher, one active version per published domain and a view of active snapshots. The publisher has no business-row read grant. |
| PostgreSQL business schemas | Source records, composite keys and policies. The `question_reader` role has restricted read grants and no registry access. [Banking and travel policies](../db/init/06-question-reader.sql) and [library policies](../db/init/07-library.sql) enforce scope. |
| Application memory | Session state, breaker, validated intents, cache keys and short-lived conversation state. No cached rows or SQL. |
| Conversation memory | Up to 256 conversations per process by default. Each holds the latest validated intent and ownership, expiry and cache isolation information. It excludes raw questions, SQL, rows and credentials. Entries expire 900 seconds after the last successful turn by default. A restart clears them. |
| Chat provider | Screened question, authorized metadata and optional previous intent. No sampled rows or SQL. |
| Optional embedding provider | Screened standalone question and embedding model name. Follow-ups skip this provider. The default feature calculation stays local. No vector database is required. |

Metadata tools omit unauthorized fields. Restricted keys needed for approved joins can appear as structural names marked `joinOnly`. The model does not receive key values from login scope. Screening cannot detect every secret in free text. Use synthetic inputs and approved providers. See [the context example](QUESTION-FLOW.md#what-the-model-sees) for exactly what leaves the app.

## Cost and failure behavior

| Situation | What happens |
|---|---|
| Exact or compatible semantic hit | Zero chat stages. The server revalidates the plan and reads fresh rows. |
| Equal validated intent after interpretation | One interpretation. Java compiles the query again. |
| No safe match | One logical interpretation. Tool rounds and retries add network requests. |
| Expired, busy, superseded or mismatched conversation ID | Return `409 CONVERSATION_UNAVAILABLE` before plan lookup, model calls or answer SQL. The user can start a new question. |
| Ambiguity or denied access | Ask for clarification or return a safe rejection. The proposed answer query does not run. |
| Embedding endpoint unavailable | Skip semantic reuse. Exact matching and validated intent reuse remain available. |
| Chat provider slow or unavailable | By default each attempt gets 10 seconds. A transient failure retries once after 1 second. Exhaustion opens the shared chat circuit for 30 seconds. A later request tests recovery. Eligible zero-chat hits can still succeed. |
| Invalid SQL, inactive RLS or database failure | Stop the report, return a safe error and withhold answer rows. No unvalidated fallback runs. |

Plan reuse reduces generation work. The cache is local to one process and defaults to 256 entries with a 900-second lifetime. Two users cannot share a plan merely because they enter the same words. Active catalog version, UTC date, role, identity, scope, model mode and authorized context all affect reuse. See [cache design](LLD.md#plan-reuse-and-concurrency) for concurrent requests and expiry.

## Deployment and limits

- **Local Docker** runs the application and PostgreSQL under [Compose](../compose.yaml). Only the app port is published on loopback. The database volume survives normal shutdown. The separate Mac bundle launches the JAR and a local PostgreSQL runtime directly.
- **Offline mode** replays known examples and can reuse safe cached plans. **Live mode** accepts new wording through the configured provider. A failing live provider never activates demo answers.
- **Bounded work** includes a 128 KiB limit per serialized model context, a two-second reporting statement timeout and a maximum of 200 returned rows, subject to a smaller catalog cap. The local role projection must fit before cache lookup. Each interpretation allows six MCP calls and 64 KiB of tool results in total. Aggregation happens inside PostgreSQL. A small result can still require scanning many rows.
- **Operational evidence** includes health at `GET /actuator/health`, request IDs, decisions, timings and cache counters. Health does not establish model availability. The [verification record](VERIFICATION.md) covers synthetic fixtures and simulated providers. Production throughput, model accuracy and token savings require workload-specific measurement.

For multiple replicas, route a conversation to the same process or provide a shared store with atomic turn updates. Account for separate sessions, plan caches and circuit state. Before a production rollout, integrate an identity provider, enforce TLS, manage secrets outside local files and load-test indexed queries and row policies against representative volumes. These are deployment considerations beyond the local assignment.

## Large catalogs

**Current behavior.** The server builds the role-authorized projection locally. QuestionResolver rejects a serialized projection over 131,072 UTF-8 bytes with `CONTEXT_TOO_LARGE` before tool discovery. Below that ceiling, metadata MCP narrows what the provider sees. A narrow tool response does not remove the initial local size limit.

**Proposed extension for larger installations.** At publication, index approved names, synonyms, definitions and relationship edges by tenant, domain, catalog version and permission set. Apply authorization before ranking. Retrieve candidate definitions and tables in bounded pages before serializing a model context. Expand each candidate along approved relationships to include keys, grain, temporal rules and dependencies. For a deposit target, this preserves the path from postings through accounts to branches and monthly targets even when the question omits accounts.

Reject stale versions and recheck permissions when loading each page. Ask for clarification if multiple meanings remain or a complete authorized path cannot fit the budget. Never truncate a scope predicate or send an unrestricted catalog. Revalidate the selected intent against the authoritative version before compilation. Measure retrieval recall on known join paths, cross-role leakage, serialized bytes, latency and provider tokens before increasing the ceiling.

See [where metadata is enough](TRADE-OFFS.md#where-metadata-is-enough) for the schema contract and the proposed approach to large catalogs. The [production omissions](TRADE-OFFS.md#what-a-production-deployment-would-still-need) explain the remaining security, capacity and operational work.
