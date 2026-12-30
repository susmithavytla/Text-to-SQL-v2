# Architecture trade-offs and limitations · Text to SQL v2.11.4

[README](../README.md) · [Architecture](HLD.md) · [Request sequence](LLD.md#one-question-from-input-to-result) · [Verification](VERIFICATION.md)

The application lets a model interpret the question, then gives Java and PostgreSQL responsibility for authorization, SQL generation and execution. That division makes an answer easier to inspect, but limits the reports the system can express.

[12 design decisions](#decisions-on-the-question-path) · [Limits of verification](#what-the-checks-cannot-prove) · [Live evaluation plan](#how-to-evaluate-a-live-model) · [Production gaps](#what-a-production-deployment-would-still-need)

## When a clarification is worth the extra turn

**“How many deposits in January 2026?”** In the [banking v1 demo](../samples/banking-v1.json), an employee could mean money coming in or accounts being opened. Both queries can be valid and authorized. They count different things.

| Question from the branch 10 employee | What the demo did |
|---|---|
| How many deposits in January 2026? | Asked which meaning to use. No answer query ran. |
| How many posted deposits in January 2026? | Counted **3 transactions** in `deposits`. |
| How many fixed deposit accounts opened in January 2026? | Counted **1 account** in `accounts`. |

The [recorded answers](observed-results.json) show why the app asks before it counts. Clarification costs the user another question, but a plausible number for the wrong metric is hard to spot. A clarification on the first question creates no saved intent. Restate that question with the missing detail.

**After a successful query**, [structured memory](LLD.md#structured-conversation-memory) retains one approved interpretation. A new period, grouping or named category can refine it. This keeps transcripts and answer rows out of later prompts. The cost is limited recall. There is no reference to a previous result row or comparison across old answers. Starting fresh changes the metric. The service can also ask users to rephrase legitimate refinements when it cannot verify the change. Use a single app instance for the demo. A distributed version needs shared state with atomic turn reservation and rotation or consistent routing for each conversation.

## Where metadata is enough

**A business rule changes.** Publishing [banking v2](../samples/banking-v2.json) excludes card loans from the issued-loan count. The January count for branch 10 changes from 4 to 3. A higher catalog version takes effect on the next request and prevents reuse of the old plan. Duplicate definition names or synonyms after normalization are rejected. A genuinely ambiguous term needs explicit choices. A domain owner must resolve conflicting business meanings and publish a corrected version.

**A new domain arrives.** The [library example](../samples/library-v1.json) reuses the Java pipeline. An operator first creates the PostgreSQL tables, grants, row-level security (RLS), [source approvals](../config/approvals.json) and [eligible scope targets](AUTHENTICATION.md#add-a-domain). Each question login has one domain, role, tenant and either a subject or a unit. The [catalog validator](../src/main/java/com/example/texttosql/validation/CatalogValidator.java) requires a sensitive `BIGINT` tenant column in every primary key and matching tenant keys in each declared many-to-one relationship. A legacy schema without these keys needs adaptation. Cross-domain joins, dashboard generation and offline recordings do not come with an upload.

New domains can use existing report operations with approved metadata. Entirely new calculations require changes to both Java compilation and verification.

**Planning and admission.** [Private MCP checks](QUERY-MCP.md) add a planning round trip to each business read, including cache hits. PostgreSQL estimates can understate repeated scans and overstate correlated filters. Thresholds need workload-specific tuning. Quotas are process-local. Login traffic, metadata queries and upstream model costs need independent limits. Statistical inference controls such as minimum cohort size remain outside this demo.

## Decisions on the question path

The first question for each design choice is what can go wrong for the person reading the answer. For example, a valid query can double a balance by joining every transaction to both joint account holders. The [critical join tests](TEST-CASES.md) check actual rows, including duplicates, dates and missing targets.

### 1. Generate intent and compile SQL with jOOQ

The model proposes an operation, fields, filters and relationship IDs. Java validates that intent, [compiles the query](../src/main/java/com/example/texttosql/service/question/JooqReportBuilder.java) and [checks the resulting SQL independently](../src/main/java/com/example/texttosql/service/question/SqlGuard.java). Catalog identifiers and bound values limit what a model response can cause the database to execute. A failed check ends the request.

The price is a smaller query language. Although jOOQ can express window functions, the application cannot currently compare quarters with `LAG`. CTEs, subqueries and arbitrary text filters also fall outside the supported subset. Extending it requires agreement between the intent contract, compiler, SQL verifier and tests. See the [validation sequence](LLD.md#from-model-output-to-approved-sql).

### 2. Define business meaning in versioned metadata

Publishing a new definition can change an answer without redeploying Java. Branch 10 issued **four** loans in January under banking v1 and **three** under v2, which excludes card loans. The active version separates old cached interpretations from new ones. Both results are valid under their respective definitions.

The domain owner must distinguish terms such as approval and disbursement. A structurally valid but incorrect definition can produce consistently wrong answers. Review changed metrics against known results before publication. The [onboarding requirements](#where-metadata-is-enough) explain which changes still require database or application work.

### 3. Retrieve authorized metadata on demand through MCP

[Metadata discovery](MCP.md) lets the model request a small part of the caller’s catalog. A direct lookup followed by interpretation usually costs two provider requests. Searching first usually costs three, before retries. Native clients offer up to five search candidates and accept up to four tables in the detail lookup. The final intent request has no tools.

A smaller schema excerpt can reduce irrelevant context. Repeated instructions, tool descriptions and network trips can still increase total tokens, latency and cost. Missing synonyms or an omitted relationship can prevent a valid answer. Compare total tokens and correct answers across small and large catalogs before claiming savings. The app never sends the entire catalog as an automatic recovery step.

### 4. Reuse similar questions conservatively

[Exact matches](../src/main/java/com/example/texttosql/cache/QueryPlanCache.java) and [semantic matches](../src/main/java/com/example/texttosql/cache/SemanticMatcher.java) can avoid a chat request. A matching structured intent can be recognized only after interpretation. Optional remote embeddings can add a separate request and disclose the screened question to the configured embedding service.

“Loans approved in January” and “loans disbursed in January” are similar phrases with potentially different answers. The cache separates callers, authorized catalog context, date and conversation state. Compatibility checks limit false matches. A stricter threshold loses reuse, while a looser threshold increases the risk of selecting the wrong report. Test pairs that differ by one month, role, operation or filter. A similarity score alone cannot establish equivalent business meaning.

### 5. Cache validated plans and fetch current rows

A balance changes from ₹45,000 to ₹50,000 after a deposit. Reusing yesterday’s result would show stale money. A plan hit still passes through validation and execution, so PostgreSQL can return the latest committed balance visible to the caller.

This choice saves interpretation work on eligible hits. Database planning, row security and query execution still consume capacity. A database outage prevents a fresh answer even when the plan is cached. Measure database time separately from model time.

### 6. Enforce access and correctness at several layers

Authentication establishes the caller. Role grants limit the metadata projection, the intent validator restricts operations, SQL inspection verifies joins and bindings, and PostgreSQL row-level security restricts visible records. These checks add latency and maintenance effort. They can also leave a reasonable question unanswered.

For example, **“How many customers are there in this branch?”** produced `UNSUPPORTED` for an authenticated employee. Banking v1 has no employee grant for account holders or customers and no direct branch key on customers. A future metric must define whether to count account holders, borrowers or both, deduplicate people and enforce branch scope. Granting access to personal details would expose more than the count requires.

### 7. Inspect the query plan before execution

The [private query MCP](QUERY-MCP.md) uses PostgreSQL EXPLAIN and limits estimated cost, rows, plan nodes, depth and joins. This can stop an expensive scan before execution, including on a cache hit. Each check adds planning work. Estimates can reject an efficient query or admit an expensive one when statistics are stale.

The reader also uses a two-second statement timeout. A 200-row demo output limit cannot bound the number of rows scanned. Tune estimates on representative data, review indexes and compare estimated and actual plans in a controlled environment.

### 8. Keep state in one application instance

Local caches, session state, conversation memory, rate counters and circuit state keep the demo simple. They disappear on restart and do not automatically coordinate across replicas. After a load balancer routes a follow-up to another replica, the new instance may have no previous intent. Per-instance admission limits can also multiply with replica count.

Consistent routing can help conversations remain on one replica. Shared storage such as Redis would require caller isolation, expiry, atomic turn rotation and an outage policy. Separate decisions are needed for distributed quotas and circuit state.

### 9. Retain one validated intent for follow-ups

[Conversation memory](LLD.md#structured-conversation-memory) supports refinements such as “What about February?” or “Only savings accounts.” It keeps prior result rows and full transcripts out of subsequent prompts. Current access and metadata are checked again.

A user cannot refer to the fifth row of an earlier report or compare the first and fifth reports. A clarification before a successful answer creates no saved intent. Expiry or a restart requires a fresh question. In [TC10](TEST-CASES.md#tc10), the savings filter leaves the total unchanged, so the test inspects the SQL predicate as well as the number.

### 10. Bound failures with timeouts, retry, fallback and a circuit breaker

[ProviderHttp](../src/main/java/com/example/texttosql/ai/ProviderHttp.java) bounds each attempt. The default timeout is 10 seconds. The [Gemini example](../config/gemini.env.example) sets 60 seconds, one retry after one second and a 30-second circuit cooldown. Two full attempts can consume about **121 seconds for one provider round**. A question may require multiple rounds. Retried attempts can incur charges.

| Event | Behavior and remaining risk |
|---|---|
| Timeout or HTTP 408, 500, 502, 503 or 504 | When configured, Gemini spends the existing retry on the second model with the same scoped prompt. A different model may interpret the prompt differently. |
| Temporary HTTP 429 | Retry stays on the same model within budget. Rapid retries can still consume quota. |
| Confirmed daily Gemini quota | Return `MODEL_QUOTA_EXHAUSTED` without retrying. A supplied retry delay pauses that endpoint in memory for up to one day. Restarting the app cannot reset the provider’s quota. |
| Invalid key, unsafe output or invalid intent | Stop without using another model to bypass the failed check. |
| Exhausted transient retries | The shared circuit opens. A new uncached request may fail immediately even after the provider recovers, until the next permitted probe. |

Two models on the same service can share an outage or quota. Independent provider redundancy would need separate credentials, data-handling approval, routing rules and equivalent safety checks. The app does not automatically transfer questions to another provider.

### 11. Share a Spring AI interface across providers

OpenAI, Gemini and Ollama use the same downstream interpretation and reporting pipeline. Operators can change the [provider settings](../README.md#2-choose-how-to-run-questions) and restart. Existing compatible endpoints remain supported.

Tool envelopes, supported model IDs, response formats, context limits, performance and quotas vary. For example, the Gemini rolling alias required the v1beta endpoint in this project. Test tool discovery, final JSON, failure handling and result accuracy for each model and version. A successful startup proves only that configuration loaded.

### 12. Build the explanation from validated evidence in Java

[AnswerBuilder](../src/main/java/com/example/texttosql/service/question/AnswerBuilder.java) uses the approved interpretation, query evidence and returned cells. This avoids an extra generation request and keeps answer rows out of the chat provider. Users can inspect the SQL and bindings. The provider still receives the screened question and selected metadata during live interpretation.

Explanations are deliberately limited. A grouped summary may highlight only the first group. The table supplies the rest. A lower loan total can establish a difference, but it cannot establish why lending fell. A causal explanation would require additional evidence and a supported analysis.

## Query limits and offline behavior

**Example of a query outside the supported subset.** “Show my loans with principal above ₹50,000” needs an arbitrary numeric comparison. The [intent validator](../src/main/java/com/example/texttosql/service/question/QueryPlan.java) accepts date comparisons, declared categories and null checks for user filters. Adding a synonym for “principal” cannot enable that comparison. Supporting it requires typed numeric bindings, validation and tests.

**Offline mode** replays [known examples](../src/main/resources/recordings.json) and can reuse eligible plans. A new question with no match requires a live provider. The app never switches to demo answers during a live outage.

## What the checks cannot prove

An authorized query can still answer the wrong question. [QuestionEvidence](../src/main/java/com/example/texttosql/service/question/QuestionEvidence.java) checks simple calendar periods, ISO as-of dates, Top-N or Bottom-N requests, category mentions, ambiguous terms and contradictory count or sum wording on dual-purpose metrics. It also checks literal “by” phrases against uniquely named fields in the role's allowed groupings. Implicit groupings, complex periods and paraphrased filters still depend on interpretation. The numeric comparison screen is deliberately conservative and can reject requests that express a result limit as “at most” followed by a number. [ProjectionGuard](../src/main/java/com/example/texttosql/service/question/ProjectionGuard.java) restricts arithmetic and operands, but cannot prove that every permitted formula implements the intended business definition.

**Nine completed browser cases received HIGH confidence and eleven received MEDIUM.** The [score formulas](LLD.md#what-the-scores-measure) describe completed checks and result coverage. They do not estimate the chance that the interpretation is correct. Clarification comes from a detected ambiguity or missing evidence. There is no calibrated confidence threshold that blocks execution.

The [29 scenarios](golden.json) cover 20 completed answers, two clarifications and seven rejections. [QuestionsHttpTest](../src/test/java/com/example/texttosql/controller/QuestionsHttpTest.java) checks the API output. [SafeQueryExecutorTest](../src/test/java/com/example/texttosql/service/question/SafeQueryExecutorTest.java) separately runs all 20 reference queries under their assigned login scopes. Both checks use the same expected rows. This catches SQL regressions but still depends on the quality of the fixture and its expected values. The [two additional API scenarios](additional-scenarios.json) record truncation, a genuine PostgreSQL timeout and recovery separately.

The [v2.11.4 verification record](VERIFICATION.md) reports 385 automated tests and [12 database checks across 10 join scenarios](TEST-CASES.md). Recorded intents and test-only date variations exercised PostgreSQL. Gemini exhausted its daily quota during the live run. The successful database checks establish expected fixture behavior. Live interpretation accuracy, end-to-end availability, token savings and million-row throughput remain unmeasured. The packages include [API examples](../README.md#5-call-the-api) and a [hand-maintained OpenAPI contract](openapi.json).

## How to evaluate a live model

This evaluation is proposed work. The recorded questions already have known replies, so they cannot measure performance on unseen wording.

1. Have domain reviewers label unseen questions with the expected decision, metric, scope, period, grouping and rows. Include nearly identical pairs that change one filter, month or role. Keep a separate set for the final check.
2. Run the selected model with a cold cache and again with a warm cache. Compare normalized rows, interpretation and explanation. Classify mistakes by intent, metadata selection, join, rule, SQL generation, execution or explanation. Record incorrect cache reuse separately.
3. Compare the fraction of correct answers in each score band with the displayed scores. Track wrong executions, unnecessary refusals and missed clarifications. Revise signals on the development set, then report results on the untouched set. Keep authorization rules independent of scores.

## What a production deployment would still need

| Area | Current limit | Next check or change |
|---|---|---|
| Login lifecycle | PostgreSQL checks authenticated browser requests except CSRF-protected local sign-out. This adds one database lookup and makes identity availability essential. | An account revision prevents stale sessions after access changes. Use an enterprise identity provider through OpenID Connect (OIDC) for MFA, recovery and external user lifecycle management. |
| Security and privacy | Database accounts, pattern-based input screening and RLS checks. Active RLS alone cannot prove policy correctness. Small aggregates can still reveal individual information. | Integrate enterprise identity, TLS and secret management. Review provider retention and optional samples. Test cross-scope access and define minimum group sizes where needed. |
| Capacity | The [reader](../src/main/java/com/example/texttosql/service/question/SafeQueryExecutor.java) opens unpooled connections. A two-second statement timeout and 200-row output cap still permit large scans. | Measure query plans, indexes, RLS overhead, concurrency and tail latency on representative data before claiming million-row capacity. Test connection pooling for scope isolation. |
| Operations and cost | Sessions, cache entries and circuit state are per instance. Request logs and logical model-call counts do not establish availability or savings. | Test restarts and multiple replicas. Track provider attempts, token usage, latency, cache hit rates and cost per correct answer. |
| Database portability | The compiler, schema inspection, EXPLAIN parser and row security depend on PostgreSQL. | Add a dialect adapter and equivalent access controls. Run cross-tenant and SQL equivalence tests before enabling another database. |
| Report coverage | The intent language has a finite set of operations. An arbitrary numeric threshold, window calculation or cross-domain join can require new semantics. | Extend the typed contract, compiler and independent checks together. Add positive, negative and duplicate-row tests. |
| Conversation and shared state | A single prior intent limits comparisons. Restarting or switching replicas can lose continuity. | Decide which refinements need history. If shared storage is necessary, expire scoped records and test atomic updates, revocation and replay. |
| Provider resilience | Both Gemini models can fail together. A model alias can change underneath a deployment. | Run outage drills, measure per-model accuracy and latency, and approve data handling before introducing any cross-provider failover. |
| Evaluation | Recorded fixtures verify expected decisions and rows for known examples. They do not establish performance on unfamiliar requests. | Maintain a held-out evaluation set with ambiguous, adversarial, unauthorized and unseen business questions. Track errors by domain, role and model version. |

## What to measure first

1. **Safety and correctness.** Check scope isolation, incorrect executions, missing clarifications and duplicate rows before optimizing response time. Include joint ownership and customers with similar names.
2. **Latency and cost.** Compare full question time at the median and 95th percentile. Split discovery, model retries, EXPLAIN and execution time. Divide provider cost by the number of correct answers, including unsuccessful attempts in the cost.
3. **Capacity and recovery.** Repeat representative queries with larger data, concurrent users, a cold cache and a provider outage. Record the rejection rate and how quickly healthy requests resume.
