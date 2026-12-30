# Verification for version 2.11.4

The clean Java 17 build passed **385 tests** with zero failures, errors or skips on fresh PostgreSQL. A second isolated database served the rebuilt JAR. All **29 golden questions** passed over HTTP using the offline provider. The 12 SQL checks in [banking-joins.sql](banking-joins.sql) matched their expected rows under the scoped reader role. These checks overlap the automated suite.

The [observations](observed-results.json) preserve 28 earlier browser captures and add the actual 2.11.4 HTTP response for `unsupported-net-interest-margin`. The new test covers both catalog versions. The evidence checker also rejects a substituted authorization error. This run did not measure hosted model accuracy or repeat the browser, Docker or cross-platform launch checks.

## Historical verification for version 2.11.3

The quota-handling build passed 384 automated tests. The [critical join test cases](TEST-CASES.md) document 10 banking scenarios with 12 database checks. The [SQL script](banking-joins.sql) includes the isolated demo role settings, and the [evidence file](join-results.json) records expected and observed rows. The database checks passed. Gemini returned a daily quota error during the live run, so live interpretation remains unverified.

## Historical verification for version 2.11.2

The fallback build passed 379 tests with isolated PostgreSQL and no skips. After adding two more checks, all 21 tests in the provider selection and fallback suites passed. These counts overlap. [GeminiFallbackTest](../src/test/java/com/example/texttosql/ai/GeminiFallbackTest.java) simulates transport failures and checks that a retry preserves the request scope, requires metadata evidence and respects the shared circuit breaker. Live fallback availability depends on the provider. Windows and Linux launch instructions are documented separately in [Setup](SETUP.md) and have not been run on those operating systems in this verification.

## Historical verification for version 2.11.1

The clean Java 17 Maven package run passed **363 tests** with zero failures, errors or skips. QuestionsHttpTest exercised all 28 cases in [golden.json](golden.json) with recorded intents, the application HTTP endpoints and a fresh PostgreSQL database. This verifies the expected decisions, execution and results for the fixtures. It does not measure live model accuracy.

[ProviderSelectionTest](../src/test/java/com/example/texttosql/config/ProviderSelectionTest.java) checks configuration, startup failures and offline isolation. [NativeProviderTest](../src/test/java/com/example/texttosql/ai/NativeProviderTest.java) runs the OpenAI and Gemini Spring AI clients against simulated HTTP responses. It checks staged metadata delivery, tool removal before final JSON, rejection of unexpected tools, missing evidence and an extra SQL field. The tests use no live generation calls. Separate read-only Gemini model lookups confirmed that gemini-flash-latest returned HTTP 404 on v1 and HTTP 200 on v1beta. The Gemini transport test checks the v1beta path for discovery and final generation. Ollama was compiled only and was excluded from testing.

## Historical evidence from version 2.10.0

**352 JUnit tests passed with zero failures, errors or skips.** The Maven package run used Java 17 and a fresh PostgreSQL 17.5 database with all eight initialization scripts. The executable JAR identifies the application as version 2.10.0. All sample records are synthetic.

[Seven-pass evaluation](EVALUATION.md) · [Two additional API scenarios](additional-scenarios.json) · [Expected cases](golden.json) · [Observed browser results](observed-results.json) · [First response](example-response.json) · [Repeated response](cache-hit-response.json) · [Semantic hit](semantic-hit-response.json) · [Intent hit](intent-hit-response.json) · [Question flow](QUESTION-FLOW.md)

## Protected reporting checks

The [private MCP](QUERY-MCP.md) returned HTTP 429 for a repeated cached report with a two-attempt test budget. With a deliberately low cost limit, a valid customer report returned HTTP 422 before execution. The [saved responses](query-budget-results.json) contain no answer SQL, bindings or rows. The default limits also passed the reference reports. These are synthetic functional checks, not throughput benchmarks.

## MCP checks

The [MCP walkthrough](MCP.md) explains the live path. The simulated provider requests search and details for a library report. Tests inspect the outbound HTTP requests, validate the composite join, exercise cache and conversation boundaries, and run approved SQL against PostgreSQL. Inventory and museum fixtures check domain independence. Offline recordings do not invoke MCP.

## Database login checks

The PostgreSQL tests covered role separation, BCrypt storage, invalid and cross-tenant scope targets, administrator protection and revision rotation. HTTP tests created users without restarting in all three sample domains. They checked browser CSRF, password reset, re-enabling, old session refusal and unauthorized scope changes. A newly provisioned branch 20 employee saw one January loan. After disable and re-enable, the earlier conversation handle was refused and the prior plan was unavailable.

In Chrome, the admin created `customer3` for tenant 1 and subject 103 using [Manage logins](manage-logins.png). That session exposed one current account with ₹78,000 and two loan principals of ₹240,000 and ₹400,000. The same browser test exercised disable, re-enable, reset and sign-in again.

In a disposable database, a new customer row appeared while the JAR was running. That row alone gave no sign-in access. Administrator provisioning enabled an immediate loan query returning zero matching rows. Removing the target prevented access and re-enabling. A separate JVM restart preserved a reset password and a disabled demo login even with the old seed variables still present.

A separate admin-only startup kept all sample accounts absent with demo seeding off. The packaged JAR then accepted a fourth test domain, `archive`, and a new role, `REVIEWER2`, using an operator approval and a tenant-aware SQL view. A new login received its assigned role and domain and was denied a banking question. This exercise covered identity and scope handling only. It did not publish a fourth reporting catalog.

## Conversation and join checks

The [banking walkthrough](../README.md#when-a-follow-up-needs-a-join) starts with a January 2026 sum of ₹20,000 for branch 10. Narrowing the report to savings accounts adds the account join and returns ₹15,000. February keeps the relationship and returns ₹750. The HTTP test repeats the sequence for branch 20 and both joint holders. It also checks that a three-table target report preserves an actual of 1 and returns null for a missing goal, percentage and outcome.

An isolated Chrome run checked the [desktop](follow-up.png) and [mobile](follow-up-mobile.png) follow-up controls, changing a period, adding a grouping, retry after refusal, cancelling a continuation, a second session for the same user, and a catalog replacement. The [joined report](joined-follow-up.png) shows the generated SQL. Browser checks use local recordings. The live pipeline test uses a simulated provider with real Spring AI and PostgreSQL. It inspects the prompt, rejects a library join missing the site key and accepts a corrected retry without losing the prior intent.

The 28 browser responses and two additional API cases were captured again for 2.10.0. The saved responses retain follow-up suggestions when available. Transient `conversationId` values are omitted because they belong to the original browser sessions.

## Latest review

The seventh pass added eight regression tests. A first question about January savings-account deposits could lose the account filter and return the branch total. The service now asks for clarification when a proposed aggregate omits that category. This also applies to categories in a different domain. A joined plan with the correct filter returns ₹15,000 for branch 10.

The date checks cover missing periods, a month substituted for one day, UTC day boundaries, invalid dates and an equality filter in the explanation. Authentication tests simulate an unavailable identity store. Form and Basic sign-in return a generic HTTP 503, and a valid CSRF-protected sign-out still clears the session.

The [sixth pass](EVALUATION.md#what-changed-in-the-sixth-pass) added six regression tests. The original version of the library test returned a completed single total through the intent cache after the model omitted the requested genre. The revised version requests clarification without executing. A valid retry returns HISTORY 2 and SCIENCE 1. The temporal regression also proved that an extra event-date restriction was previously accepted and is now rejected.

The [evidence checker](check_evidence.py) uses full API responses for the 29 golden cases, the two additional API cases and recovery. It checks required OpenAPI fields, expected metadata and rows, parameter names, explanation content, execution flags, score factors and reason codes. The [negative controls](test_check_evidence.py) include a wrong refusal code and ten individual mutations and cover all eight failure categories. This does not measure how well a live provider generalizes.

## Java package checks

The [package guide](CLASS-WALKTHROUGH.md#where-to-find-the-code) describes 78 main Java source files, 27 test classes and a shared test fixture. Java 17 `jdeps` found no application package cycles. The identity store uses its own connection pool. The [eighth migration](../db/init/08-identities.sql) adds the identity schema and preserves existing logins on a repeat run. The [OpenAPI contract](openapi.json) includes the four administration routes.

## Banking domain checks

The [banking schema](../db/init/02-banking.sql) created 12 tables with 12 primary keys and 16 foreign keys. Two foreign keys point to the tenant registry. The [reporting catalog](../samples/banking-v1.json) covers the other 11 tables and 14 relationships, including two optional references. The [README](../README.md#tables-and-relationships) lists the keys and explains the three-table EMI calculation.

The [golden dataset](golden.json) has 28 banking cases and one travel case. Banking produced 19 completed answers, two clarifications and seven rejections. The travel question also completed. Two checks independently use the expected rows.

1. The HTTP test submits each question in offline mode. Completed cases must match the exact sets of tables, relationships and applied rules as well as the normalized rows. Stopped cases must withhold SQL and return zero rows. The ambiguous deposit case checks the catalog's clarification text.
2. The executor test runs each of the 20 reviewed reference queries with the corresponding [login scope](../config/demo-users.json) through the read-only PostgreSQL role. Some reference queries use CTEs or subqueries to calculate the answer differently. These test-only statements never enter the app's SQL generation path. Compiled statements still require approval as a single flat `SELECT`.

| Additional check | Observed outcome |
|---|---|
| Reuse bank-local customer 101 and loan 5001 | Principal was ₹500,000 for bank 1 and ₹9,000,000 for bank 2. The other joint holder had no matching loan. The database denied access to customer names. |
| Branch 20 loan target | January returned actual 1 and target 0. February returned actual 0 and a null target. Both responses kept the actual, returned null for the rate and outcome, and reported relevance 0.73 with `CALCULATION_UNAVAILABLE`. |
| Empty result versus clarification | The March home loan query executed with zero rows and a warning. The ambiguous deposits question returned confidence 0.30 without executing answer SQL. |
| Seed inspection in a fresh database | Two bank 1 customers share the name Asha. Account 1004 is closed, loan 5006 is pending, and card 402 has no payment account. Four payment records exist for loan 5001, installment 1 in bank 1. Posted payments through January 31 total ₹4,000. |

The seed inspection used the disposable fixture owner's connection. Application users and the reporting role received no additional grants.

## Two additional API checks

[Recorded requests, setup, assertions and responses](additional-scenarios.json) cover conditions outside the 29 golden cases. Both used a disposable PostgreSQL database and a running application.

- **Database timeout.** A separate transaction held an exclusive lock on the loan table. The planning lock wait expired before the answer statement began. The request stopped and returned HTTP 503 with `DATABASE_ERROR`, no SQL, no parameters and zero rows. After rollback, the next request missed the cache and returned 4.
- **Row limit.** A test-only second catalog version kept v1 definitions and set the row limit to one. “Show my loans” returned one AUTO loan, two truncation flags, a warning and `ROW_LIMIT` with relevance 0.85. This temporary catalog is separate from the supplied banking v2 business rule change.

## Documentation examples

A fresh copy of the packaged Mac demo ran the [README](../README.md), [HLD](HLD.md), [LLD](LLD.md) and [walkthrough](CLASS-WALKTHROUGH.md) examples against a temporary PostgreSQL database. The demo used the offline model. The checks also matched response request IDs to their HTTP headers and verified that duplicate catalog publication returned HTTP 409.

| Scenario | Observed |
|---|---|
| Same January loan question, two employee logins | 4 in branch 10 and 1 in branch 20. Branch 10 returned 3 after banking v2 was published. |
| Same joint account question, two customer logins | Both saw the shared savings balance of ₹45,000. Each initial request had its own cache miss. |
| Top two loan types by principal and an exact repeat | HOME ₹800,000 and PERSONAL ₹100,000 on both requests. The repeat executed with zero model stages. |
| Four library questions in [walkthrough order](CLASS-WALKTHROUGH.md#trace-it-yourself) | All returned 3. The cache types were `NONE`, `EXACT`, `SEMANTIC` and `INTENT`, with 2, 0, 0 and 1 logical stages respectively. |

The design documents include six standalone [SVG diagrams](diagrams), including the [cache lookup sequence](diagrams/sequence.svg) and the [LLM retry and recovery sequence](diagrams/llm-recovery.svg). Readers can open these without a Markdown diagram plugin.

## Historical test inventory

| Suite | Count | Coverage |
|---|---:|---|
| [MetadataMcpTest](../src/test/java/com/example/texttosql/mcp/MetadataMcpTest.java) | 3 | SDK discovery, filtering, strict arguments, unknown tools, scope overrides and concurrent isolation |
| [MetadataTurnTest](../src/test/java/com/example/texttosql/ai/MetadataTurnTest.java) | 3 | Returned evidence, repeated IDs, call and byte limits |
| [AuthenticationFailureTest](../src/test/java/com/example/texttosql/config/AuthenticationFailureTest.java) | 2 | Identity store outage during form and Basic sign-in, CSRF and local sign-out |
| [IdentityIsolationTest](../src/test/java/com/example/texttosql/repository/IdentityIsolationTest.java) | 5 | Separate credentials, scope validation, revision rotation, administrator and hash constraints |
| [LoginPasswordsTest](../src/test/java/com/example/texttosql/config/LoginPasswordsTest.java) | 2 | Salted BCrypt, UTF-8 and length boundaries |
| [SessionHttpTest](../src/test/java/com/example/texttosql/web/SessionHttpTest.java) | 12 | Live provisioning, revocation, password reset, authentication, redirect destinations, cookies, session rotation, CSRF enforcement, old session invalidation and isolated CLI credentials |
| [CatalogValidatorTest](../src/test/java/com/example/texttosql/validation/CatalogValidatorTest.java) | 114 | All four catalog snapshots, keys, role grants, dependency cycles, filters and temporal comparisons |
| [CatalogServiceTest](../src/test/java/com/example/texttosql/service/catalog/CatalogServiceTest.java) | 8 | Publication order and the server's ceiling on permissions |
| [PostgresCatalogTest](../src/test/java/com/example/texttosql/repository/PostgresCatalogTest.java) | 7 | Physical schema, publication races, conflicts and rollback |
| [OnboardingHttpTest](../src/test/java/com/example/texttosql/controller/OnboardingHttpTest.java) | 5 | Admin authorization, JSON decoding, request IDs and safe logs |
| [JooqReportBuilderTest](../src/test/java/com/example/texttosql/service/question/JooqReportBuilderTest.java) | 4 | Dynamic schema, named bindings, composite key tampering and intent-only resources |
| [LiveModelTest](../src/test/java/com/example/texttosql/config/LiveModelTest.java) | 17 | Spring AI, separate system prompts, typed JSON, retries, timeouts, shared breaker and recovery |
| [LiveQuestionPipelineTest](../src/test/java/com/example/texttosql/service/question/LiveQuestionPipelineTest.java) | 19 | Follow-up prompt privacy, rotating handles, composite-key join rejection and retry, admin publishes library, unseen question, role-filtered prompts, real query, cache reuse, identical vectors for different requests, conflicting dates, dropped grouping on a warm cache, version change, embedding outage and rejected model replies |
| [ModelContextTest](../src/test/java/com/example/texttosql/service/question/ModelContextTest.java) | 9 | Plan-specific SQL context, join dependencies, restricted fields, role-specific definitions, enum intersection and isolated samples across tenants, branches and sites |
| [OfflineSqlModelTest](../src/test/java/com/example/texttosql/demo/OfflineSqlModelTest.java) | 4 | Matching sample, role, wording and previous intent across multiple domains |
| [SafeQueryExecutorTest](../src/test/java/com/example/texttosql/service/question/SafeQueryExecutorTest.java) | 12 | Plan cost refusal and recovery, All 20 reference queries, reused bank-local keys, restricted names, inactive row security, isolated principals, read-only transaction, timeout and cap |
| [QueryProtectionTest](../src/test/java/com/example/texttosql/service/question/QueryProtectionTest.java) | 5 | Recursive cost and row checks, invalid plan shape, plan depth, node count, rolling quotas and active permit release |
| [QueryGuardTest](../src/test/java/com/example/texttosql/service/question/QueryGuardTest.java) | 15 | Indirect row-policy dependencies, all 72 executable fixtures including 29 follow-up cases, percentage and temporal expressions, complete event history, join multiplicity, ranking, changed values, invalid join paths, unsafe SQL and restricted fields |
| [QuestionsHttpTest](../src/test/java/com/example/texttosql/controller/QuestionsHttpTest.java) | 10 | Per-revision cache isolation, conversation ownership and replay, new joins, retained constraints, scoped overviews, all 28 scenarios, exact metadata sets, clarification, scores, missing and zero targets, version change and truncation |
| [QuestionServiceTest](../src/test/java/com/example/texttosql/service/question/QuestionServiceTest.java) | 33 | Cache-hit quotas, cost refusal and fresh retry, Screening, single-day ranges and date equality, missing category and period, numeric thresholds, ambiguous terms, count versus sum, scores, failed-read cache exclusion, blocked calls, malformed output, changed rules, examples opt-out, concurrent requests and fresh execution |
| [ConversationMemoryTest](../src/test/java/com/example/texttosql/cache/ConversationMemoryTest.java) | 4 | Identity, session, tenant, role, catalog changes, expiry, eviction, disabled memory, one writer, rotation and retry |
| [FollowUpGuardTest](../src/test/java/com/example/texttosql/service/question/FollowUpGuardTest.java) | 8 | Initial and follow-up category checks, period inference, named categories, unchanged constraints, authorized joins, omitted parent fields, detail and as-of rules |
| [QueryPlanCacheTest](../src/test/java/com/example/texttosql/cache/QueryPlanCacheTest.java) | 6 | Expiry, eviction, disabled cache, key isolation, failed plans and simultaneous requests |
| [QuestionEmbeddingModelTest](../src/test/java/com/example/texttosql/ai/QuestionEmbeddingModelTest.java) | 7 | Endpoint and payload validation, redirects, response size, timeouts and malformed vectors |
| [SemanticCacheTest](../src/test/java/com/example/texttosql/cache/SemanticCacheTest.java) | 27 | Previously unseen domain, synonym and calendar equivalence, independent intent lookup, literal constraints, expiry and failed replays |
| [QuestionEvidenceTest](../src/test/java/com/example/texttosql/service/question/QuestionEvidenceTest.java) | 7 | UTC calendar years and relative months, dates across operations, rankings, abbreviations, leap years, comparisons and protected literals |
| [StoredCatalogCompatibilityTest](../src/test/java/com/example/texttosql/config/StoredCatalogCompatibilityTest.java) | 4 | Stored version compatibility and strict upload schema |

Tests found a parser case where an IN expression contained the following AND conditions inside its right operand. The validator now checks each condition separately and requires the IN list to consist entirely of typed parameters. Additional tests rejected unsupported calendar units and comparison operators after those constraints moved into catalog metadata.

## Live chat resilience

The live model tests used a local HTTP server to simulate delayed responses, dropped connections, rate limits and temporary provider errors. They checked that a failed interpretation opened the interpretation circuit, verified zero outgoing requests during the pause and confirmed recovery after the configured interval. Permanent HTTP errors, redirects and malformed replies stopped without retry. The tests also verified that a timeout could open the circuit with retries disabled.

HTTP integration tests cover authenticated MCP negotiation, discovery, direct and interpreted reports, stale versions, authority checks and rejection of caller-supplied SQL or identity fields.

## Sign-in and role checks

Chrome opened the [sign-in page](login.png) when visiting either protected home page while signed out. A wrong password returned HTTP 401. Correct credentials rotated the HttpOnly session cookie and routed each login to the permitted screen. Missing CSRF tokens stopped browser POSTs. Signing out cleared the protected view in the other open tab. Reusing the same browser for the second customer showed that customer's products.

| Demo login | Verified overview on banking v1 |
|---|---|
| [employee](employee.png) | Six issued loans with ₹15,60,000 principal and four posted deposits totaling ₹20,750 |
| employee2 | One loan with ₹1,50,000 principal and one deposit of ₹8,000 |
| [customer](customer.png) | Three accounts and four loans, including a ₹5,00,000 home loan |
| customer2 | Two accounts and two loans, including a ₹3,00,000 home loan |
| admin | No access to banking dashboards. The onboarding workspace allows publication. |

The ₹45,000 joint savings balance appeared for both account holders. Each saw their own loans. Requests supplying a role, tenant, branch or customer identifier to the overview returned HTTP 400. A user from another domain received no banking dashboard. Separate [mobile sign-in](login-mobile.png) and [customer](customer-mobile.png) checks used a 375-pixel viewport.

## Cache checks

- Tests used a synthetic observatory domain with no question examples. A synonym changed the wording while preserving the metric. A catalog with no synonyms could reuse an equivalent month spelling. Fully different wording reused an independently validated intent even with semantic lookup disabled.
- The HTTP tests supplied identical embeddings for different requests and unrelated vectors for equivalent intents. A safe synonym could skip interpretation. An embedding outage or weak similarity still allowed the intent lookup to reuse SQL after one logical interpretation. An exact repeat made no provider request.
- Changed grouping, filter or month requires fresh validation and compilation.
- Six simultaneous identical questions shared one pair of model calls and performed six query executions. Scoped identity, date, version, TTL, eviction and failed-replay checks apply to the shared store and intent index.
- The [banking browser check](semantic.png) returned 920000 for one branch and 150000 for another after a metric synonym change. Travel returned 2. In the [library intent check](intent.png), a full rephrasing reused SQL after one local interpretation. After one checkout was returned in the disposable database, a synonym question reported 2 instead of 3 with zero model calls and a fresh validated execution.
- The earlier compatibility run loaded a saved banking catalog from v2.2. Its obsolete phrase list was ignored and the stored version remained unchanged. The browser published v2 normally during the same run.

## Browser and launch checks

Chrome exercised all 28 questions via the UI against a running JAR and PostgreSQL. Twenty returned matching results, two requested clarification and six rejected the question. Each stopped case returned zero rows without executing the proposed answer query. Separate browser sessions checked role-specific examples, publication of a new version, onboarding another domain and a [375-pixel question screen](question-mobile.png).

| Check | Observed |
|---|---|
| Employee, January 2026, banking v1 and v2 | Count went from 4 to 3 after publication in the same running application |
| Customer, overdue installments at 31 January | Remaining amount 6,000 |
| Cross-customer access check | Access restricted by the authenticated subject and tenant |
| Missing or zero denominator | Rate and comparison unavailable, warning returned |
| New library upload, offline replay | DESK 2 and KIOSK 1 |
| New phrasing, live API adapter with scripted replies | HISTORY 2 and SCIENCE 1, composite join and observed categories checked |
| Email or spaced card number in question | HTTP 403, zero model calls, input withheld |
| Model asks to group by a sensitive ID | HTTP 403 after interpretation, no SQL generation |
| Model returns changed filter, incomplete join or unsafe statement | HTTP 422, no answer query |
| Malformed model JSON | HTTP 502, raw provider reply withheld |

An earlier Mac launcher check used an extracted ZIP in a directory containing spaces. It initialized a private PostgreSQL instance, started the packaged JAR, asked an employee question and published library v1. A clean stop and restart in live mode retained the publication. An HTTP stand-in returned an interpretation and SQL for an unrecorded question. The resulting all-date count was 4. Repeating it executed the query again without any additional provider requests. An unlisted rewording reused SQL after one interpretation request. Only the referenced table supplied example values. No tested credentials or private input markers appeared in the inspected logs. Automatic browser opening and clipboard writes were disabled during the launcher check.

## What the checks establish

The live integration uses the actual Spring AI ChatClient, HTTP transport, Spring Security, validation and PostgreSQL. Provider replies were controlled locally. Both chat and embedding endpoints were simulated. No hosted provider was contacted. Real-provider accuracy, token cost and production cache hit rates remain unmeasured. Offline answers use recordings and the same execution checks. The `modelCalls` field counts logical stages, including local replay and stages blocked by the circuit. HTTP retries do not increase the count. The executed field describes the answer query, independently of any authorized sample lookup.

Confidence and relevance are diagnostic scores. Confidence weights the wording of the metric, period evidence, metadata, SQL validation and execution. Relevance weights the metric, grouping, filters and result coverage. Truncation and missing operands reduce coverage. A high score cannot prove that the user's intent or a calculation was interpreted correctly. Validate a chosen model using separately reviewed questions before relying on it.

The Mac run used Java 17 and Python 3.9. Both Compose YAML files parsed, and the shell and JavaScript syntax checks passed. With a simulated Docker CLI, the launcher selected offline mode for a new unconfigured demo, preserved existing settings and credentials, and stopped when the reader role was missing. Docker was unavailable, so the image build and Compose deployment remain unverified.

## External MCP interoperability

The standalone [Java client](../examples/ReportClient.java) connected over loopback to the executable JAR with REPORT_MCP_ENABLED=true. It initialized the MCP connection, discovered buildAndRunReport and received four January loans for the seeded employee. This exercised SDK 0.18.3 against the offline interpreter and a fresh PostgreSQL instance. Third-party clients, hosted LLMs and remote TLS termination were outside this run.
