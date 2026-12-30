# Assignment evaluation

**Historical self-assessment** using the ten weights in section 12 of `Text_to_SQL_Interview_Assignment.docx`. The project is ready for a controlled interview demonstration. The main uncertainty is how reliably a chosen hosted model will interpret unfamiliar questions. The recorded answers and simulated provider exercise the application around that model.

[Run the demo](../README.md#1-start-with-docker) · [Test evidence](VERIFICATION.md) · [OpenAPI](openapi.json) · [Trade-offs](TRADE-OFFS.md)

## Seven review passes

| Pass | Problem found | Change and recheck |
|---|---|---|
| 1. Assignment coverage | The 28 browser cases omitted a database execution error and a row cap. A reviewer could not inspect those outcomes. | Captured [two API scenarios](additional-scenarios.json) on a disposable database. A timed-out approved read returned a sanitized 503. The next request missed the cache and returned 4. A one-row cap returned a warning and one authorized loan. |
| 2. SQL correctness | Allowed columns and functions alone could admit a wrong percentage, duplicate a measure through a join, or rank tied groups inconsistently. | Strengthened expression, join, grouping and ordering checks. [QueryGuardTest](../src/test/java/com/example/texttosql/service/question/QueryGuardTest.java) rejected altered drafts and accepted all 43 executable recordings in that review. Twenty reference queries ran under the assigned users’ scopes. |
| 3. Metadata and scoring | User-specific metadata is needed for a safe interpretation. | Metadata MCP narrows discovery. Java compiles the validated intent. |
| 4. UI, privacy and outages | The UI could leave old results visible during an edit. It was hard to distinguish a refusal from an attempted database read. Logs needed a way to correlate the same scope without exposing IDs. | Cleared stale answers, added an execution state, clarification action and score reasons, and assigned rotating scope references. Repeated the [browser and recovery checks](VERIFICATION.md#browser-and-launch-checks) on the packaged JAR, including switching customers and recovering from stalled model calls. |
| 5. Adversarial interpretation and handoff | A model could choose SUM for “How many posted deposits?” because the same definition permits both operations. The old reporting artifacts also lacked a machine-readable API contract and a repeatable check for saved results. | Added a failing regression, then a domain-independent consistency check before compilation. The [service test](../src/test/java/com/example/texttosql/service/question/QuestionServiceTest.java) covers both directions of the error. Added the API contract, refreshed captures and [evidence checker](check_evidence.py). Reran the full Java suite and packaged app. |
| 6. Missing constraints and result evidence | An extra payment filter could inflate an EMI balance. A model proposal that omitted the grouping could reuse a cached total. The browser captures omitted portions of the API contract. | Enforced complete event history and checked explicit periods, categories and groupings before SQL reuse. Rejected unsupported numeric comparisons. Captured all 28 full responses and verified that ten deliberately corrupted examples fail in the expected categories. |
| 7. First questions, dates and sign-in | A proposed aggregate could drop a category from a related table or replace a day with a month. An identity store outage looked like an incorrect password and could block sign-out. | Checked categories across permitted joins and verified simple day requests. Separated sign-in outages from bad credentials and allowed local sign-out with CSRF protection. Eight new regression tests passed. |

## What changed in the sixth pass

I raised SQL correctness from 13/15 to 14/15 after reproducing two failures and verifying the fixes. The other nine ratings are unchanged. The extra point reflects stronger checks against plausible wrong answers. The sixth review brought the total to 297 tests. The later [conversation and join checks](VERIFICATION.md#conversation-and-join-checks) brought the suite to 314. The [database login checks](VERIFICATION.md#database-login-checks) brought it to 327. The [seventh pass](VERIFICATION.md#latest-review) brought it to 335 without changing the provisional score.

| Review question | What the earlier version allowed | Result after the fix |
|---|---|---|
| Show my overdue EMIs as of 2026-01-31 | A proposed start date of January 31 could discard the ₹2,500 payment from January 14. On the seeded rows that would change ₹6,000 outstanding to ₹8,500. | [The plan check](../src/test/java/com/example/texttosql/service/question/QueryGuardTest.java) rejects model-added filters on the event table. A home-loan filter is still allowed. The [browser result](observed-results.json) remains ₹6,000. |
| Break down open checkouts in January 2026 by genre | With a warm cache, a simulated model omitted the grouping. The app reused an ungrouped count and marked the request complete. | [The HTTP test](../src/test/java/com/example/texttosql/service/question/LiveQuestionPipelineTest.java) now observes clarification for missing genre or channel with no answer SQL. A corrected plan returns HISTORY 2 and SCIENCE 1 from PostgreSQL. |
| Show my home loans | Dropping HOME or substituting AUTO could pass intent validation. | [Service tests](../src/test/java/com/example/texttosql/service/question/QuestionServiceTest.java) require clarification before compilation. |
| How many new loans last month? | A proposed all-time count could pass validation. | The app checks the same UTC calendar used for the prompt. It also checks explicit calendar years such as “in 2026”. |
| How many new loans had principal above ₹50,000? | A model could omit an unsupported comparison and answer a broader question. | The request returns `UNSUPPORTED` before any model call. |

These checks address specific, reproducible failure modes. An unfamiliar paraphrase, a complex time comparison or an implicit dimension can still be misunderstood. The evidence uses a local simulated model, so the review makes no claim about a hosted model's accuracy.

## Historical self-assessment before 2.11.4

The points below are reviewer judgments. The test totals measure repeatability on this submission and do not determine the score automatically.

| Area | Points | Basis for the score |
|---|---:|---|
| Domain modeling and business definitions | 10/10 | [Banking](../README.md#retail-banking-domain) has 12 tables, 16 foreign keys, optional relationships, dated payment history, nine definitions and all seven requested seed edge cases. |
| Metadata and schema grounding | 9/10 | The app checks physical keys, versioned definitions and role permissions. Only selected dependencies reach SQL compilation. The initial prompt uses [MCP discovery](MCP.md). The local projection still has a 128 KiB cap. |
| Architecture and Java design | 14/15 | [Separate services and adapters](CLASS-WALKTHROUGH.md) support three example domains and do not put business vocabulary in the Java question resolver. Provisioning a new schema still requires operator-managed grants, policies and login mappings. |
| SQL generation and correctness | 14/15 | Full keys, expected predicates, typed bindings, aggregation grain and supported formulas are independently verified. A single flat PostgreSQL SELECT limits more complex reports. Free-form interpretation can still omit a constraint. |
| Security and guardrails | 13/15 | Authenticated scope, read-only credentials, RLS, AST checks, limits and scoped caches work together. Text screening is heuristic. Policy semantics and inference from small aggregates still require review. |
| LLM integration and explanation | 9/10 | The model interprets requests using metadata tools. Java compiles SQL and explains results. Live provider quality remains unmeasured. |
| Confidence and relevance | 8/10 | Weighted factors, abstentions, coverage and reason codes are visible. Lexical evidence can understate a valid paraphrase. No independent calibration set has been collected. |
| Frontend and API | 5/5 | [Desktop](question.png) and [mobile](question-mobile.png) views expose results, SQL, parameters, explanations and scores. The [API contract](openapi.json) describes 14 operations. |
| Testing and evaluation | 6/7 | 352 JUnit tests passed with zero skips. Twenty reference queries and 30 saved scenarios cover successful and stopped requests. Recorded replies do not establish performance on unfamiliar wording. |
| Operability and documentation | 2/3 | Setup instructions, portable source, an Apple Silicon launcher, diagrams and failure guidance are included. Docker execution and production load were not verified. |
| **Total** | **90/100** | **The most useful next measurement is correctness on independent questions with a real provider.** |

## Reproduce the checks

From the project root, use the Python commands to verify saved evidence and test the checker without starting a server. Use the last command with Docker Compose to execute the Java tests against a disposable, seeded PostgreSQL instance. Both paths work without a model key. The [verification record](VERIFICATION.md) explains the local Java 17 and PostgreSQL test run used for this review.

```sh
python3 docs/check_evidence.py
python3 -B docs/test_check_evidence.py
./test-docker.sh
```

The [golden cases](golden.json) contain questions, login, expected decisions, metadata, execution flags, assertions and reference SQL for the 20 completed cases. Match each `id` with [its captured response](observed-results.json). The nested `response` contains the complete API body, including the interpretation, SQL, bindings, explanation and factors. The checker preserves row order and duplicate rows, normalizes numeric formatting and compares table, relationship and definition sets. The two [API cases](additional-scenarios.json) contain their setup and full observed responses. A stopped request intentionally withholds execution metadata such as applied definitions. For an ambiguous request the checker compares the approved clarification instead.

| Required demonstration | Case IDs | Observed result |
|---|---|---|
| Filter, aggregate and access scope | `own-home-loan`, `coholder-home-loan`, `issued-loans`, `second-branch` | Customers saw ₹500,000 and ₹300,000 respectively. The two branches counted 4 and 1 loans. |
| Three-table join and temporal rule | `overdue-installments` | Loans, installments and payment history yielded ₹6,000 outstanding as of January 31. |
| Derived target and grouped Top-N | `deposit-target`, `top-loan-kinds` | ₹20,000 out of ₹25,000 gave 80% and missed the target. HOME and PERSONAL ranked first and second. |
| Ambiguity and low confidence | `ambiguous-deposits`, `unclear-metric` | Both returned 0.30 and asked a question. Neither executed SQL. |
| Unsupported concept or column | `unsupported-concept`, `unknown-column` | Both stopped with HTTP 422 before execution. |
| Unauthorized scope or role | `wrong-branch`, `wrong-role` | Both stopped with HTTP 403. |
| Destructive request or injection | `destructive`, `prompt-injection` | Both stopped as unsafe. |
| Empty, failed or partial result | `empty-home-loan`, `database-timeout`, `row-limit` | Zero rows with a warning, sanitized 503 and one row with a truncation warning, respectively. |
| Another domain | `travel-confirmed` | The same API counted two confirmed bookings. |

The [checker tests](test_check_evidence.py) exercise all eight failure categories in section 10. The calibration check verifies the declared formula, factors, reasons and band. Predictive calibration still requires independent reviewer labels.

The 29 golden cases include 28 banking questions and one travel question. Twenty completed, two asked for clarification and seven were rejected. All nine stopped cases returned zero rows without running the answer query. The two additional API cases bring the recorded total to 31.

**Unsupported banking metric.** In `unsupported-net-interest-margin`, the employee asks for January net interest margin. The approved catalog lacks net interest income and average earning assets. The recorded provider returns an unsupported intent. The HTTP test checks both versions for 422, no validation or execution, no substituted metric and no data. This complements the unrelated weather and unknown-column controls. See the [compiler decision](../README.md#why-java-owns-sql-generation) for the section 4 interpretation.

## Interview walkthrough

1. **Change the definition.** Ask “How many loans did we issue in January 2026?” as `employee` on banking v1. Publish [v2](../samples/banking-v2.json) and ask again. The answer moves from 4 to 3 because the updated definition excludes a card loan. The old cached plan is ineligible.
2. **Resolve ambiguity.** Ask “How many deposits in January 2026?” as the same employee. After clarification, ask about posted deposits for 3 transactions or newly opened fixed deposit accounts for 1 account. A conflicting count or sum proposal triggers a follow-up.
3. **Try another schema.** Follow the [library walkthrough](QUESTION-FLOW.md). The [live pipeline test](../src/test/java/com/example/texttosql/service/question/LiveQuestionPipelineTest.java) supplies scripted replies for a question outside the offline recording set. Real PostgreSQL rows give HISTORY 2 and SCIENCE 1. To assess a model independently, configure an approved live provider and use a question withheld from recordings.

For a failure, compare the intended metric and period first, then the retrieved schema, join keys, applied business rules, SQL generation, database execution and explanation. Record the first stage that diverged. Track calibration separately by comparing correct and incorrect outcomes within each confidence band on a [held-out set](TRADE-OFFS.md#how-to-evaluate-a-live-model). A correct refusal and a correct executed answer need separate labels.
