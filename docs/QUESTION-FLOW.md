# How a question becomes SQL

A librarian asks **How many books checked out during January 2026 are still with readers? Rank the genres from most to fewest.** The library catalog was published after startup. The report uses the uploaded definitions and relationships. Java contains no library SQL templates. The [integration test](../src/test/java/com/example/texttosql/service/question/LiveQuestionPipelineTest.java) supplies controlled model replies so we can inspect interpretation requests and verify the resulting database rows.

## Follow the request

```text
POST /api/questions  {domainId, question, optional conversationId}
  → Authenticate the principal and resolve the domain and role
  → Check input, active catalog, operator approvals and physical schema
  → For a follow-up     Reserve the turn and revalidate the previous intent
  → Exact lookup        Match normalized question, caller and current context
  → Standalone only     Try semantic matching with conserved qualifiers
  → On a miss only      Spring AI requests metadata through MCP and interprets the question
  → Check intent        Validate the proposed or cached plan against the catalog
  → Check wording       Clarify ambiguity or reject contradictory interpretations
  → For a follow-up     Verify the change against the previous intent and wording
  → Compare intent      Detect a matching validated interpretation
  → Private query MCP   Revalidate, compile with jOOQ and verify using SqlGuard
  → Plan check          Verify row policies, then check EXPLAIN estimates before running
  → PostgreSQL          Enforce row scope, read-only mode, timeout and row cap
  → On success          Save the plan, replace the prior intent and rotate the ID
  → Response            Show data, SQL, meaning, limitations and request ID
```

[QuestionService](../src/main/java/com/example/texttosql/service/question/QuestionService.java) holds one catalog version for the entire request. A new publication applies to the next question. [QuestionResolver](../src/main/java/com/example/texttosql/service/question/QuestionResolver.java) screens for unsafe instructions and likely private identifiers. In live mode, the LLM handles vocabulary, paraphrases, dates and ambiguity. Plan reuse requires no administrator-maintained questions or domain-specific Java code.

### How a follow-up works

After a completed report, the client may send the current wording and the latest server-issued ID. [ConversationMemory](../src/main/java/com/example/texttosql/cache/ConversationMemory.java) verifies the authenticated scope, session and full catalog before giving the service a previous intent. The service revalidates that intent. The live interpretation prompt receives it as `previousIntent`. The model never receives a conversation handle.

[FollowUpGuard](../src/main/java/com/example/texttosql/service/question/FollowUpGuard.java) checks that a report has not changed subject, lost an existing constraint or gained an unexplained change. A new grouping or category must have evidence in the wording and catalog. A date change must agree with the requested period. Existing checks on the plan, SQL and row scope still apply.

The private conversation partition and previous intent separate exact and typed-intent lookups. Short follow-ups never trigger embedding or semantic reuse. Only successful execution advances memory. A failed request leaves the previous ID usable until its original expiry. For the complete [state transitions](LLD.md#structured-conversation-memory), see the low-level design.

### How automatic caching works

[QueryPlanCache](../src/main/java/com/example/texttosql/cache/QueryPlanCache.java) holds a bounded set of successful plans. All three lookups share one partition key derived from the authenticated identity, role, tenant, customer or unit, domain, model mode and authorized context. That context includes the schema, catalog version and current UTC date. Approval, input and physical schema checks run first.

| API cacheType | When a plan is reused | Logical interpretation stages |
|---|---|---:|
| EXACT | Same normalized question in the same partition | 0 |
| SEMANTIC | Independently equivalent metric or month wording with unchanged qualifiers, and sufficient similarity | 0 |
| INTENT | A fresh validated interpretation equals a saved intent in full | 1 |
| NONE | Interpret once and compile locally | 1 |

**Semantic matching before chat.** [MetricMention](../src/main/java/com/example/texttosql/cache/MetricMention.java) looks at the current role's business definitions. It can recognize a single unambiguous count or sum expressed with another name for the same metric. The complete text on both sides of that name must agree. The matcher also recognizes equivalent full and short English month names with an explicit year, even without a synonym list. It does not drop other words or change dates, quoted values, ordering or amounts. An ambiguity, an overlapping term, mixed operations or a new qualifier means the question goes to interpretation. Complex, filtered or grouped plans cannot take this shortcut.

For example, after a successful **How many open checkouts in January 2026?**, a librarian can ask **How many unreturned books in January 2026?** The two metric names come from the existing library definition. An added channel, different month or different grouping requires a new interpretation. A high vector score cannot override these checks.

[SemanticMatcher](../src/main/java/com/example/texttosql/cache/SemanticMatcher.java) ranks compatible plans by cosine similarity. The default minimum is 0.86, configurable in (0, 1]. This score is a threshold for candidate selection and cannot guarantee correctness. The default local implementation builds a 512-dimensional feature vector from the original words and a version with equivalent terms and dates normalized. It uses no neural model or additional service. It is conservative about new expressions.

**Intent caching after interpretation.** On a miss, the model interprets the complete question. Once the plan and wording checks pass, the intent index compares the full [QueryIntent](../src/main/java/com/example/texttosql/dto/ai/QueryIntent.java) record within the partition. This includes metric, operation, tables, fields and their order, filters and values, joins, date interval, grouping, sort, limit and the other record fields. This is an independent lookup. No similarity threshold, synonym, example question or available embedding service is required. Count, sum and detail reports can use it. Calculations stay exact-only because the same operands can support different formulas.

**Optional embedding service** uses the Spring AI [QuestionEmbeddingModel](../src/main/java/com/example/texttosql/ai/QuestionEmbeddingModel.java) adapter. In live mode, set these variables in a private `.env` and restart. Use an endpoint you are authorized to send questions to.

```dotenv
SEMANTIC_CACHE_ENABLED=true
SEMANTIC_CACHE_PROVIDER=remote
SEMANTIC_CACHE_MIN_SIMILARITY=0.86
EMBEDDING_URL=http://127.0.0.1:11434/v1/embeddings
EMBEDDING_MODEL=your-installed-embedding-model
EMBEDDING_KEY=
```

This example assumes a compatible service on the same Mac. In Docker on Mac use `host.docker.internal` to reach a host service. Outside the allowed local hosts use HTTPS with a dedicated embedding key. The app never substitutes the chat key. The embedding request contains just the screened question and model name. Do not enter private information. Offline mode stays local. A remote request can add cost and latency even on a miss. Calibrate the threshold against reviewed questions for the chosen provider.

An exact hit makes no embedding request. An eligible question sends at most one per request. Refusals at the input guard never reach either provider. The adapter has a three-second deadline, rejects redirects and limits response size and vector length. If embedding fails or returns unusable data, independent intent lookup can still save the compiled querying call. A new plan needs interpretation. The app never switches to offline recordings after a provider failure. The API reports `execution.embeddingCalls` separately from `execution.modelCalls`.

**Storage and freshness** — Entries hold a validated interpretation, digests and optional vector. Results, full prompts and sample lists are excluded. Treat vectors and bindings as sensitive in-memory data. All paths revalidate the intent and SQL, then execute through the restricted PostgreSQL role. Failed replays evict the associated plan. Clarifications, refusals and failed queries never seed the cache. A new phrasing can become an exact hit after successful execution. It inherits the original expiry. Only an independently interpreted question can seed a new semantic entry. Reuse through similarity alone cannot create a chain of approximate matches.

Simultaneous identical requests can share one successful generation while executing separate database reads. Entries expire 900 seconds after insertion by default. Above 256 entries, the least recently used entry is evicted. Use `PLAN_CACHE_TTL_SECONDS` (0–86400) and `PLAN_CACHE_MAX_ENTRIES` (0–10000) to tune these bounds. Either value at zero disables all plan reuse. Set `SEMANTIC_CACHE_ENABLED=false` or `INTENT_CACHE_ENABLED=false` to turn off the respective lookup. Both flags off leave only exact matching. Restarting clears memory.

### What the model sees

Metadata MCP supplies authorized descriptors on demand. No database rows are added to the model input. The full local context is limited to 128 KiB. Live interpretation uses a circuit breaker with a bounded timeout and retry. A logical stage may include multiple metadata tool rounds. See [discovery](MCP.md) and [the report tool](REPORT-TOOL.md).

The interpretation stage returns an untrusted [QueryIntent](../src/main/java/com/example/texttosql/dto/ai/QueryIntent.java). This is an example from the test.

```json
{
  "status": "RESOLVED",
  "operation": "COUNT",
  "metric": "open_checkouts",
  "table": "checkouts",
  "groupBy": ["books.genre"],
  "joins": ["checkouts_to_books"],
  "from": "2026-01-01",
  "until": "2026-02-01",
  "sort": "DESC"
}
```

`CLARIFY`, `UNSUPPORTED`, `FORBIDDEN` and `UNSAFE` stop before compilation. Clarifications use an approved catalog question or a safe generic prompt. Users can resubmit the complete question. A model's `RESOLVED` status grants no access.

[QueryPlan](../src/main/java/com/example/texttosql/service/question/QueryPlan.java) verifies the operation, grants, dependency paths, public fields, grouping and date interval. It derives mandatory filters from metadata independently. The library catalog supplies the OPEN condition.

[QuestionEvidence](../src/main/java/com/example/texttosql/service/question/QuestionEvidence.java) then compares the current wording with the validated plan, including on a cache hit. These checks can stop a request before compilation.

| Wording | What the service checks | If the check fails |
|---|---|---|
| A single explicit month such as January 2026 | The interval starts January 1 and ends just before February 1 | `422 INVALID_INTENT` |
| “as of 2026-01-31” or “top 2” | The cutoff date, or the requested limit and sort direction | `422 INVALID_INTENT` |
| “Last month”, “this month” or “in 2026” | The exact calendar interval agrees with the UTC date in the prompt | `422 INVALID_INTENT` |
| “Yesterday” or “on 2026-01-24” | A date equality or one-day range covers the requested day. Relative days use UTC. | `200 CLARIFICATION_REQUIRED` for a missing day or a broader range |
| “By genre” or “by channel” | A uniquely named, authorized grouping is present, even when the model omitted the join needed for it | `200 CLARIFICATION_REQUIRED` |
| A named category such as SAVINGS on a permitted related table in an aggregate, or HOME on the main table of a detail query | The plan preserves the category filter, including simple exclusions such as “without KIOSK” | `200 CLARIFICATION_REQUIRED` |
| An ambiguous catalog term such as “deposits” | The question names exactly one permitted choice and the plan uses it | `200 CLARIFICATION_REQUIRED` |
| A named aggregation in an aggregate question | The plan includes the named rule | `200 CLARIFICATION_REQUIRED` |
| “How many” or “how much” for a rule allowing both count and sum | The model chose the compatible operation. The service also checks “total” with the declared value column. | `200 CLARIFICATION_REQUIRED` |

The resolver rejects direct numeric comparisons such as “above ₹50,000” before calling the model because the intent cannot bind arbitrary numeric filters. The checks can miss unfamiliar wording. Direct matches for a metric or table, grouping and period also inform the scores. A valid paraphrase can receive a lower score. Review the interpretation and SQL to confirm the question was understood.

The host passes a validated intent into QueryMcp. [JooqReportBuilder](../src/main/java/com/example/texttosql/service/question/JooqReportBuilder.java) renders one parameterized SELECT from catalog identifiers, composite keys, approved expressions and typed bindings. SqlGuard checks the full syntax tree before JDBC can run it. The equivalent SQL below illustrates the operation.

```sql
SELECT b.genre, COUNT(*) AS total
FROM library.checkouts x
JOIN library.books b ON x.network_id = b.network_id
                    AND x.site_id = b.site_id
                    AND x.book_no = b.book_no
WHERE x.status = :p0
  AND x.checked_out_on >= :p1
  AND x.checked_out_on < :p2
GROUP BY b.genre
ORDER BY total DESC, b.genre ASC
```

The values are OPEN, 2026-01-01 and 2026-02-01. The signed-in scope is supplied independently to PostgreSQL. The result for the demo librarian is HISTORY 2 and SCIENCE 1.

### Independent checks

[SqlGuard](../src/main/java/com/example/texttosql/service/question/SqlGuard.java) parses the candidate with JSqlParser. It permits one flat SELECT and verifies schema, table aliases, every composite join key, condition values, binding types, ordering and limit. It reconstructs the checked clauses and rejects extra SQL. [ProjectionGuard](../src/main/java/com/example/texttosql/service/question/ProjectionGuard.java) verifies detail fields, approved aggregates, grouping and a small set of arithmetic operators. Sensitive columns are limited to declared joins and the required internal row grain. Replacing a genre with a book identifier, skipping a key, changing a filter or adding an OR condition stops execution.

[SafeQueryExecutor](../src/main/java/com/example/texttosql/service/question/SafeQueryExecutor.java) uses a dedicated database role and a read-only transaction with local scope settings, a two-second statement timeout, a hard cap of 200 rows and the catalog limit. It verifies that row security is active on each proposed table and on the tables used by the declared access paths. The provider receives neither the results nor any database credentials. [AnswerBuilder](../src/main/java/com/example/texttosql/service/question/AnswerBuilder.java) builds the summary from returned cells. Review the explanation, SQL and parameters to check that the interpretation matches the intended question.

## Add a domain

Provision its schema, read grants and row policies. Configure trusted [approvals](../config/approvals.json) and [eligible scope targets](AUTHENTICATION.md#add-a-domain), then let an admin publish a validated JSON catalog and create scoped logins. The [library sample](../samples/library-v1.json) shows the minimum working example with two tables, a composite relationship, role scope, two definitions and approved categories. Existing trusted configuration is loaded at startup. A catalog upload alone cannot give itself new permissions.

New domains using this vocabulary need no Java changes. Supported operations are DETAIL, COUNT, SUM and constrained CALCULATE. Derived rules can set periodUnit to DAY, MONTH, QUARTER or YEAR. Temporal rules identify an eventTable, eventStatus, eventDateColumn and dateComparison. A classification may use dateComparison and compareToZero. Earlier metadata using paymentTable, paymentStatus and paymentDateColumn still loads. Unsupported SQL structures or new computation types need a reviewed extension to validation. The checks protect the data boundary but cannot prove that every arithmetic formula matches an English definition.

[Admin onboarding](ADMIN-ONBOARDING.md) · [Walkthrough](CLASS-WALKTHROUGH.md) · [Verification](VERIFICATION.md) · [Setup](../README.md)
