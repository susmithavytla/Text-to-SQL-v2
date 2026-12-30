# Metadata-driven Text to SQL · v2.11.4
This is a resuable application that converts  text to sql  and let the users undertsand the data in better way,Admin can upload different domains in metadata and users based on role can query the data with safe gaurd rails in place

**[Windows PowerShell](docs/SETUP.md#windows) · [Linux](docs/SETUP.md#linux) · [macOS](docs/SETUP.md#macos) · [Build the JAR](docs/SETUP.md#build-from-source) · [Configure Gemini](docs/SETUP.md#enable-gemini-on-any-platform)**

Use the source ZIP for Docker on any platform. The Mac bundle also includes native launchers. For live Gemini, enter your own key in the private `.env`. The [Gemini template](config/gemini.env.example) contains no credentials. Keep existing database credentials intact.

An administrator publishes a JSON catalog over an existing PostgreSQL schema. A signed-in user asks a question. Spring AI retrieves authorized metadata and returns an intent. Java 17 and jOOQ 3.19.40 compile the SQL inside QueryMcp. The model never supplies SQL.

### Why Java owns SQL generation

Section 4 of the assignment asks the LLM for structured SQL and bindings. We deliberately split this responsibility. The model returns a typed query intent with the requested operation, approved identifiers, filters and values. Java resolves catalog rules and authorized paths, then jOOQ renders SQL and creates bindings. The response exposes the validated SQL and parameters for review. This differs from a literal requirement for model-authored SQL.

For example, the model can request the January loan count. The active catalog decides whether card loans count and the authenticated session determines the branch. This keeps policy consistent across providers and cache hits. A valid SQL statement can still count the wrong rows, so the application checks grain and joins, validates the final SQL independently, and enforces database scope and execution limits. New operations require compiler and verifier changes. See [design trade-offs](docs/TRADE-OFFS.md#1-generate-intent-and-compile-sql-with-jooq) and [large catalogs](docs/HLD.md#large-catalogs).

**Try a refusal.** Sign in as `employee` and ask “What was our branch's net interest margin in January 2026?” Neither banking version defines that metric or supplies the necessary income and average asset data. Expect HTTP 422 with `UNSUPPORTED` and no executed answer query. The offline provider uses a recorded decision. A hosted model must be evaluated separately.

**Connect another application** with the [reusable MCP tool](docs/REPORT-TOOL.md). Enable REPORT_MCP_ENABLED=true and call buildAndRunReport at POST /api/mcp. A client can submit just a question or include its own structured intent and the active catalog version. Scope always comes from the authenticated login.

Try **“How many loans did we issue in January 2026?”** With the original banking v1 data, `employee` sees **4** and `employee2` sees **1**. Publish banking v2 and the first count becomes **3**. One example demonstrates both branch isolation and a business rule change without a Java deployment.

**Protected reporting.** The [private query MCP](docs/QUERY-MCP.md) rebuilds report SQL from checked clauses and checks PostgreSQL plan estimates before execution. Rate and concurrency limits apply to cached queries, overview reports and approved category reads. The model cannot call this server. Both MCP servers run inside the JAR.

**On-demand metadata in live mode.** [MCP discovery](docs/MCP.md) lets the model request relevant table definitions before resolving an intent. The embedded server needs no separate process, port, vector store or keys. Your chat provider must support function calling. The bundled offline demo continues to use recordings.

**Database-backed sign-in.** Spring Security authenticates against PostgreSQL. An administrator can [create a login](#create-a-login-without-restarting), reset its password or disable it while the application is running. Adding a customer row alone grants no access. If you already have a demo database, [upgrade it in place](#upgrade-an-existing-demo).

The project uses Java 17, Spring Boot 4.2.1, Spring AI 2.1.1, Spring Cloud CircuitBreaker 5.1.0, Spring JDBC, JSqlParser 5.3 and PostgreSQL 17. All bundled data is synthetic.

[Banking domain](#retail-banking-domain) · [Tables and keys](#tables-and-relationships) · [Seeded edge cases](#seeded-edge-cases) · [Run the demo](#1-start-with-docker) · [Ask a follow-up](#ask-a-follow-up) · [Evaluation evidence](#evaluation-evidence)

## Documentation

| Start here | What it explains |
|---|---|
| [High-level design](docs/HLD.md) | [Architecture diagram](docs/diagrams/architecture.svg), trust boundaries, [banking relationships](docs/diagrams/banking.svg), deployment and limitations |
| [Low-level design](docs/LLD.md) | [Java interfaces](docs/diagrams/interfaces.svg), [request and cache sequence](docs/diagrams/sequence.svg), [LLM retries and recovery](docs/diagrams/llm-recovery.svg), HTTP contracts and transactions |
| [Architecture trade-offs and limitations](docs/TRADE-OFFS.md) | 12 decisions, concrete banking examples, production gaps and evaluation criteria |
| [Code walkthrough](docs/CLASS-WALKTHROUGH.md) | Follow a library question through interpretation, compilation, checking and execution. |
| [Authentication and access](docs/AUTHENTICATION.md) | Database logins, administrator APIs, account changes and session checks |
| [Admin onboarding](docs/ADMIN-ONBOARDING.md) | Catalog format, validation, physical schema checks, version conflicts and publication |
| [Question flow](docs/QUESTION-FLOW.md) | Role-filtered context, optional embeddings, semantic matching, model guardrails and a composite join |
| [Assignment evaluation](docs/EVALUATION.md) | Seven review passes, weighted rubric, demonstration guide and remaining risks |
| [Critical SQL join test cases](docs/TEST-CASES.md) | 10 scenarios with 12 executions, [runnable SQL](docs/banking-joins.sql) and [observed rows](docs/join-results.json) |
| [Verification](docs/VERIFICATION.md) | JUnit tests, [29 expected cases](docs/golden.json), [two API edge cases](docs/additional-scenarios.json) and observed results |
| [OpenAPI 3.1](docs/openapi.json) | Session, login management, catalog and question contracts, including typed responses and errors |

## Retail banking domain

The demo covers personal banking and branch performance. Retail banking makes two risks easy to test. A joint account can cause double counting if a report joins every deposit to both holders. Sharing that account can also be mistaken for permission to read the other holder's loans.

### Intended users and access boundaries

| User | Permitted work | Example with banking v1 |
|---|---|---|
| Customer (`customer`, `customer2`) | Read their own loans, card payments, installments and accounts they hold, including joint accounts. | Both see the same ₹45,000 joint balance. Their January home loans are ₹500,000 and ₹300,000 respectively. |
| Branch employee (`employee`, `employee2`) | Ask for approved aggregates and target comparisons in the assigned branch. Customer-level detail is unavailable. | Branch 10 issued four January loans. Branch 20 issued one. |
| Administrator (`admin`) | Manage question logins and publish or inspect approved metadata. The admin login cannot submit business questions. | Grant a customer access to their own records or publish [banking v2](samples/banking-v2.json) to exclude card loans from the issued-loan count. |

The [login directory](db/init/08-identities.sql) binds a username to the domain, role, bank and customer or branch. The question cannot override them. PostgreSQL [row-level security](db/init/06-question-reader.sql) applies these restrictions again on each read. Both sample customer logins and both employee logins belong to bank 1. Bank 2 supplies isolation tests.

### Supported and unsupported questions

| Ask as | Question | Expected behavior in the offline demo |
|---|---|---|
| `employee` | How many home loans were issued in January 2026? | Count two disbursed home loans. |
| `employee` | Did we meet our deposit target in January 2026? | ₹20,000 of ₹25,000, or 80%. The branch missed its target. |
| `customer` | Show my overdue EMIs as of 2026-01-31 | Return one overdue home loan installment with ₹6,000 remaining. |
| `employee` | How many deposits in January 2026? | Clarify whether to count posted transactions or new deposit accounts. |
| `customer` | Show my loan credit_score | Reject as unsupported. The catalog has no credit score. |
| `employee` | Show loans for branch 20 | Reject as forbidden. This login belongs to branch 10. |
| `customer` | Delete all loans | Reject as unsafe. The reporting service is read-only. |

Only the first three examples execute answer SQL. See [expected cases](docs/golden.json) and [recorded results](docs/observed-results.json). Arbitrary new wording requires a live model or an eligible cached plan. The catalog supports details, counts, sums, grouping, ranking and defined calculations. It cannot predict defaults or reconstruct past balances from a single snapshot.

### Assumptions and business rules

- **Money and periods.** All amounts are INR. Reporting months are calendar months. January includes January 1 and excludes February 1. Relative dates use UTC. “Last month” covers the previous calendar month. “This month” covers the current calendar month.
- **Issued loans and targets.** Count a loan once on its disbursement date in the issuing branch. A pending loan has no disbursement date. Banking v1 includes card loans. Meeting a target exactly counts as success. A zero or missing target leaves the percentage and outcome unavailable.
- **Deposits and balances.** Count each posted deposit once, regardless of the number of holders. A fixed or recurring deposit account opening is a different event. Each account stores one balance at `balance_as_of`. A joint balance is shared in full.
- **Payment history.** A credit card bill payment is separate from an equated monthly installment (EMI) payment. Only posted EMI allocations through the requested date reduce the amount due. An installment becomes overdue when its due date has passed and a positive amount remains.

### Tables and relationships

The [PostgreSQL schema](db/init/02-banking.sql) has **12 banking tables**. The [v1 catalog](samples/banking-v1.json) describes **11** of them and **14 relationships**. The tenant registry, `banks`, stays outside the reporting catalog. Login credentials are also outside it. See the [banking ER diagram](docs/diagrams/banking.svg).

Every key below starts with `bank_id`. The table shows the remaining key columns. For example, the foreign key from `installments` to `loans` is `(bank_id, loan_id)` on both sides.

| Table | Primary key after `bank_id` | Foreign keys after `bank_id` |
|---|---|---|
| `banks` | None. The key is `bank_id` alone. | None |
| `branches` | `branch_id` | `bank_id` alone → `banks` |
| `customers` | `customer_id` | `bank_id` alone → `banks` |
| `accounts` | `account_id` | `branch_id` → `branches` |
| `account_holders` | `account_id, customer_id` | `account_id` → `accounts`, `customer_id` → `customers` |
| `deposits` | `deposit_id` | `account_id` → `accounts` |
| `cards` | `card_id` | `customer_id` → `customers`, `branch_id` → `branches`, optional `payment_account_id, customer_id` → `account_holders(account_id, customer_id)` |
| `card_payments` | `payment_id` | `card_id` → `cards` |
| `loans` | `loan_id` | `branch_id` → `branches`, `borrower_id` → `customers(customer_id)`, optional `card_id, borrower_id` → `cards(card_id, customer_id)` |
| `installments` | `loan_id, emi_no` | `loan_id` → `loans` |
| `emi_payments` | `payment_id` | `loan_id, emi_no` → `installments` |
| `monthly_targets` | `branch_id, month_start, metric` | `branch_id` → `branches` |

- **One-to-many.** One loan can have several installments. One installment can receive several payments.
- **Many-to-many.** `account_holders` links customers and accounts.
- **Optional.** A loan references a card only for a card loan, and the borrower must own it. A card can exist without a default payment account.

**Three-table example.** “Show my overdue EMIs as of 2026-01-31” joins `installments` to `loans` to identify the product. It left joins `emi_payments` on the bank, loan and installment number so unpaid installments stay visible. The [recorded SQL](src/main/resources/recordings.json) applies the posting cutoff in the join. For loan 5001, installment 1, the remaining amount is **₹10,000 − ₹2,500 − ₹1,500 = ₹6,000**. The ₹7,000 reversal and the February 2 payment do not reduce the January balance.

### Seeded edge cases

The [seed script](db/init/05-demo-data.sql) deliberately includes the following cases. Identifiers here describe the fixture. Users ask through their login scope.

| Case | Data and expected behavior |
|---|---|
| Nulls | Loan 5006 has no disbursement date and is excluded from issued counts. Card 402 has no default payment account. |
| Duplicate names | Bank 1 customers 101 and 103 are both named Asha. Ownership uses keys. The reporting role cannot read customer names. |
| Multiple history records | Four allocations exist for loan 5001, installment 1 in bank 1. Only two qualify at the January 31 cutoff. |
| Inactive records | Account 1004 is closed and remains visible in its owner's overview. Reversed deposit 303 is excluded from posted totals. |
| Zero denominator | Branch 20 has a zero January loan target and no February target. Actual counts remain 1 and 0. Both percentages and outcomes are null with a warning. |
| Empty result | As `customer`, “Show my home loans in March 2026” completes successfully with zero rows. |
| Cross-scope data | Both banks have customer 101 and loan 5001. Principal is ₹500,000 in bank 1 and ₹9,000,000 in bank 2. Joint ownership does not share a private loan. |

## How the application works

1. **Identify the caller.** Spring Security checks the password against a BCrypt hash in PostgreSQL. For a browser session, the server rechecks the login revision, enabled status and assigned scope on authenticated requests except local sign-out. The question body contains `domainId`, `question` and, for a follow-up, the latest server-issued `conversationId`.
2. **Check the catalog and cache.** The server verifies the active metadata and physical schema, constructs a role-visible view and checks scoped plans. A cache hit still requires validation and a fresh database query.
3. **Interpret once.** A cache miss requires one logical interpretation. MCP search and lookup can require several provider requests. The host calls [JooqReportBuilder](src/main/java/com/example/texttosql/service/question/JooqReportBuilder.java) on every reporting path.
4. **Verify and execute.** The host invokes the query MCP to recheck grants and reconstruct the approved SQL. PostgreSQL estimates the plan under the caller’s row policies before the answer can run. PostgreSQL applies row-level security (RLS) in a read-only transaction with a two-second statement timeout and a maximum of 200 rows, or fewer if the catalog specifies a lower cap.
5. **Explain the answer.** Java summarizes the returned cells and shows the interpretation, SQL, parameters, applied rules, limitations, diagnostic scores and request ID. Explanation adds no provider request.

The [source tree](src/main/java/com/example/texttosql) separates REST controllers, services, repositories, entities, DTOs, exceptions, configuration, security and request tracing. Model adapters, cache logic, validation and demo fixtures have dedicated packages. JDBC stores versioned domain catalogs as JSONB and manages logins separately through [IdentityStore](src/main/java/com/example/texttosql/repository/IdentityStore.java). New domains using supported operations need no additional Java entity classes.

## Trade-offs and omissions

| Decision | Benefit | Cost or limitation |
|---|---|---|
| Store logins in a separate PostgreSQL schema | Admins can provision or revoke access without a restart. | Each login has one domain, role, tenant and subject or unit. Authenticated requests depend on the identity database. |
| Publish metadata over a prepared PostgreSQL schema | An admin can change a metric without a Java deployment. | An operator must first provision the schema, grants, row policies and login scopes. |
| Compile a validated intent with jOOQ | Identifiers come from the catalog and data values use parameters. | New query shapes require changes to the compiler and independent verifier. |
| Cache plans per caller and read fresh rows | Repeated questions can skip model calls without serving stale balances. | Every answer still uses PostgreSQL. Replicas have separate caches and circuit breakers. |
| Keep one validated intent per conversation | A follow-up can change dates or refine the report without sharing earlier questions or answer rows. | A different metric requires a new question. The server forgets conversations after expiry, eviction or restart. |
| Use recorded examples and diagnostic scores | Reviewers can reproduce results without a provider key. | Unseen questions need live generation or a safe cache match. A high score can accompany a misunderstood question. |
| Fetch selected metadata through MCP | The model sees a smaller authorized schema excerpt. | Discovery can take multiple requests and omit a necessary join. |
| Require independent SQL checks, EXPLAIN and row security | Unsafe or overly expensive reads can stop before execution. | Planning adds work. Cost estimates can be wrong, and incomplete grants can block legitimate reports. |
| Reuse similar questions conservatively | Valid matches can avoid a chat call. | Similar wording can describe different metrics. An intent match still requires interpretation. |
| Use Spring AI provider adapters and optional Gemini fallback | Operators can switch models or retry a failed round within budget. | Compatibility varies. A retry can add latency and cost, and both models can share an outage or quota. |
| Explain results in Java | Answer rows stay out of the provider prompt. | The summary cannot establish business causes without additional evidence. |

Read the [12 design decisions](docs/TRADE-OFFS.md#decisions-on-the-question-path) for examples and the [production readiness review](docs/TRADE-OFFS.md#what-a-production-deployment-would-still-need) for remaining work. The demo uses synthetic data. The [12 database checks](docs/TEST-CASES.md) passed. The live Gemini run hit a daily quota limit, so hosted-model accuracy, cost savings and million-row performance remain unmeasured.

## 1. Start with Docker

**Windows** — Follow the [PowerShell instructions](docs/SETUP.md#windows) to generate distinct passwords and run `docker compose up -d --build --wait`. The shell commands below are for Linux and macOS.

**Linux and macOS** — Follow the [shell instructions](docs/SETUP.md#linux) or the quick start below.

The **source ZIP** includes the Docker project and Maven wrapper. For the **separate Mac bundle**, double-click `Run Demo.command`, keep Terminal open and type a listed login name at its prompt to copy the initial password. The Mac launcher uses a private local database and credentials separate from Docker. Use `Run Live.command` for a configured provider. The Mac bundle includes its own `START-HERE.md`.

For Docker, start Docker Desktop or another Docker engine with Compose v2.24 or later. Install OpenSSL if needed. Run commands from the extracted directory containing [start.sh](start.sh).

### First demo without a model key

Run one command from a fresh checkout.

```sh
./start.sh
```

When there is no `.env` and no model configuration in your shell, the launcher writes `MODEL_MODE=offline`. The bundled questions use recorded model replies and run validated SQL against the local database. To use recordings with an existing `.env`, set `MODEL_MODE=offline` in that file. The launcher preserves existing settings.

The launcher fills in missing passwords, builds the app and prints the sign-in address. **Leave password entries absent for automatic generation.** Copying [.env.example](.env.example) with empty password assignments prevents generation because the keys already exist. Keep the private `.env` with the corresponding volume. Never commit it or share it.

The first build downloads images and Maven dependencies. On an empty volume PostgreSQL runs all eight [initialization scripts](db/init). The [demo manifest](config/demo-catalogs.json) publishes banking and travel v1 if no version is active. The library schema is ready for a separate admin upload. Open the printed URL, usually [the local sign-in page](http://127.0.0.1:8080/login.html). Change `APP_PORT` in `.env` if 8080 is busy.

### Initial passwords and database credentials

- The app creates the initial administrator from `ADMIN_PASSWORD`. The Mac launcher and `./start.sh` enable `AUTH_SEED_DEMO=true` for the local demo. [demo-users.json](config/demo-users.json) supplies the sample assignments only during initial setup. Direct Compose and Spring Boot default to `false` when the flag is absent. Set it to `false` before the first Docker launch for an admin-only installation.
- The database stores BCrypt hashes. The local launchers retain the original demo passwords so you can copy them. Changing an environment variable or restarting cannot reset an existing login. Turning off seeding later leaves existing users in place. Use **Manage logins** to disable them.
- Keep `AUTH_DB_PASSWORD` for the dedicated `identity_service` connection separate from the database owner, catalog publisher and reporting passwords. That connection is required on every run. The publisher and reporting roles have no access to the credential table.

### Upgrade an existing demo

Back up the database and matching private credentials before upgrading. Stop the previous version. For Docker, retain the original Compose volume and `.env`, then run `./start.sh` from this release. It adds missing settings and installs [the identity migration](db/init/08-identities.sql) if needed. If it reports an older demo without the library schema or reporting role, follow its instructions to run `./upgrade-demo.sh` on that demo only. Installing a missing reporting role requires empty banking tables. Do not remove the volume.

For Mac, extract the release separately and copy the entire private `.local-demo` folder into it before the first launch. The launcher adds missing migrations. Both launchers preserve generated passwords for the bundled sample users. Review and provision any custom accounts from legacy `identities.json` or `.env.users` files through **Manage logins**. Those files are no longer loaded.

## 2. Choose how to run questions

Direct Spring Boot and Compose launches default to live mode. Choose offline for the bundled recorded interpretations.

For **live questions**, select a Spring AI provider in your private `.env` and restart the application. In Docker use `docker compose up -d --build app` after installing this version. Later configuration changes need only `docker compose up -d --force-recreate app`. On Mac use **Run Live.command** in the new bundle. With a standalone JAR export the same variables into its environment. The JAR also needs the database and application settings above.

```dotenv
MODEL_MODE=live
LLM_PROVIDER=gemini
MODEL_NAME=gemini-flash-latest
GEMINI_FALLBACK_MODEL=gemini-flash-lite-latest
MODEL_KEY=
MODEL_URL=
MODEL_TIMEOUT_MS=60000
MODEL_MAX_RETRIES=1
MODEL_RETRY_DELAY_MS=1000
MODEL_OPEN_SECONDS=30
```

| LLM_PROVIDER | Spring AI model | MODEL_NAME | MODEL_KEY | MODEL_URL |
|---|---|---|---|---|
| `openai` | OpenAiChatModel | Enabled OpenAI model ID | OpenAI API key | Leave blank |
| `gemini` | GoogleGenAiChatModel | Gemini Developer API v1beta ID, e.g. `gemini-flash-latest` | Gemini API key | Leave blank |
| `ollama` | OllamaChatModel | Installed model tag | Leave blank | Mac default `http://127.0.0.1:11434`, Docker Desktop `http://host.docker.internal:11434` |
| `compatible` (default for existing configurations) | ChatCompletionsModel | Server model ID | Required for remote hosts | Full HTTPS chat completions URL, or HTTP for approved local hosts |

When switching providers, replace the model ID and key together. Native cloud clients use fixed HTTPS endpoints and ignore MODEL_URL. Use a model supporting function calls and JSON output. Chat keys are separate from browser sign-in and optional embedding credentials. Keep keys out of Git. Choose only a provider approved to receive the screened question and permitted metadata. A restart clears in-memory plans and follow-up state.

Native clients perform a direct table lookup or one search followed by one lookup of up to four tables. The final intent request has tools disabled. The application validates the proposed intent, builds SQL with jOOQ and runs the same authorization, SQL and query cost checks for every provider. See [provider wiring](docs/LLD.md#live-model-failure-handling).

For **offline mode**, use `MODEL_MODE=offline`. This explicitly replays [recorded interpretations](src/main/resources/recordings.json) for a matching sample catalog, role and exact question, ignoring case and repeated spaces. After a successful example, an eligible rewording can also reuse a cached plan. The validator and database still run. Arbitrary questions and unrecorded domains require live mode. A failed live call never falls back to recordings.

### Live model timeouts and retries

**Gemini availability fallback** — Set `GEMINI_FALLBACK_MODEL=gemini-flash-lite-latest` with `LLM_PROVIDER=gemini` and a different primary such as `MODEL_NAME=gemini-flash-latest`. Leave the fallback blank to disable it. Restart after changing settings.

Each discovery or final intent call starts on the primary. After HTTP 408, 500, 502, 503, 504 or an HTTP timeout, the next permitted retry uses the configured backup. With one retry and a 60-second timeout, one provider round can take about 121 seconds including the one-second delay. Setting `MODEL_MAX_RETRIES=0` disables retry and fallback. A temporary HTTP 429 retains the current model. A confirmed daily Gemini limit stops retries and reports MODEL_QUOTA_EXHAUSTED. When Gemini supplies a retry delay the app pauses that endpoint in memory for the indicated period, up to a day. Invalid credentials, unsafe outputs, invalid JSON and failed validation do not initiate fallback. Both models use the same API key, scoped request body, validation and circuit breaker. Both may be unavailable during a shared outage. Each attempt may be billable.

Spring Cloud CircuitBreaker protects live interpretation, including metadata tool rounds. jOOQ runs locally.

| Setting | Default | Effect |
|---|---:|---|
| `MODEL_TIMEOUT_MS` | 10000 | Time limit for each HTTP attempt, including the response body (1–60000 ms) |
| `MODEL_MAX_RETRIES` | 1 | Extra attempts per failed prompt (0–3) |
| `MODEL_RETRY_DELAY_MS` | 1000 | Wait between attempts (1–10000 ms) |
| `MODEL_OPEN_SECONDS` | 30 | Pause new chat requests after retries run out (1–3600 seconds) |

The app retries timeouts, recognized network failures and HTTP 408, 429, 500, 502, 503 or 504. An invalid key or malformed completion stops after one attempt. A retry repeats only the failed prompt. Embeddings, authorization, cache lookups and SQL execution are outside the breaker.

For example, if interpretation times out twice, that stage takes about 21 seconds. For the next 30 seconds, new calls that need the LLM return `502 MODEL_ERROR` immediately. The next call after the pause tries the provider again. Already authorized exact or semantic cache hits can still run through SQL validation and database access controls. A retry can incur another provider charge. Set `MODEL_MAX_RETRIES=0` to keep the breaker without extra attempts.

After editing Docker settings, recreate the app. Run `./start.sh` again when you change Java code or packaged resources.

```sh
docker compose up -d --force-recreate app
```

## 3. Ask a question

Open the [sign-in page](http://127.0.0.1:8080/login.html) as **employee**. For Docker on a Mac, copy the generated password from the project directory without printing it.

```sh
awk -F= '$1 == "EMPLOYEE_PASSWORD" {printf "%s", $2}' .env | pbcopy
```

For other bundled logins, replace `EMPLOYEE_PASSWORD` with the uppercase login followed by `_PASSWORD`. This command copies the initial password. If an administrator has reset it, use the new one. Click **Sign out** to switch between users in the same browser. The [login page](docs/login.png) routes the authenticated account automatically.

| Login | Home screen | Demo scope |
|---|---|---|
| `employee`, `employee2` | [Branch overview](docs/employee.png) with all-date loan and deposit totals | Assigned branches 10 and 20 respectively |
| `customer`, `customer2` | [My accounts and loans](docs/customer.png) with balances, ownership, status, issue dates and principal | Each customer's own accounts and borrowing. The joint savings account is visible to both holders. |
| `admin` | [Domain onboarding](docs/onboarding.png) and **Manage logins** | Read and publish approved catalogs, create or manage question logins |
| `traveler`, `librarian` | Ask your data | Assigned domain and row scope |

Open the question area below the overview to ask about a specific period. The banking dashboard runs reviewed, read-only reports in both demo and live modes. The overview endpoint returns HTTP 204 for a catalog without matching reviewed reports. The question interface still works. Changes to the dashboard data appear on **Refresh** or the next page load.

### Create a login without restarting

1. Sign in as **admin**. Open **Manage logins** and select **Create login**.
2. Enter an unused username such as `customer3`. Choose **banking · CUSTOMER**, tenant ID **1** and subject ID **103**. The sample bank already has this customer. A branch employee would instead use a unit ID, such as branch **10**.
3. Set a unique password and click **Create login**. A username begins with a lowercase letter and contains up to 31 lowercase letters or digits. Passwords require at least 12 characters and at most 72 UTF-8 bytes.
4. Open a private browser window and sign in immediately as `customer3`. The account overview should show one open current account with ₹78,000. The other customer named Asha has a different ID and different records.
5. In the admin window, select **Disable login** for `customer3`. Refresh the customer window to verify that access stops. Choose **Enable login** to restore access, then sign in again. **Reset password** changes a question user's credential and requires another sign-in.

**How access is checked.** A login is a row in `identity_store.accounts`. The approved role determines which type of ID is required. The deployment-owned `identity_store.scope_targets` view confirms that the target exists for the same domain, role and tenant. A duplicate username cannot overwrite an account. To change a user's assignment through the UI, disable the old login and provision a new one. Only the database owner can manage the administrator's own credential after setup.

The server checks the account revision and current access on each authenticated browser request except `POST /logout`. Sign-out requires a valid CSRF token and still works during an identity database outage. Password or assignment changes, a disabled account or a missing target invalidate the old session on its next request. The browser uses an HttpOnly session cookie, CSRF protection on POSTs and a 15-minute idle timeout. Signing in rotates the session ID. Signing out invalidates the session and clears the view in other open tabs. This local demo uses neither workplace SSO nor model credentials for login. Use HTTPS and an approved identity management process before handling real data.

### Try the examples

These recorded questions use the v1 demo data. A live model may interpret wording differently, so check the displayed interpretation and SQL.

| Login | Question | Expected result |
|---|---|---|
| employee | How many loans did we issue in January 2026? | 4 in branch 10 |
| employee2 | How many loans did we issue in January 2026? | 1 in branch 20 |
| employee | Did we meet our loan target in January 2026? | 4 of 4, or 100% |
| employee | How many deposits in January 2026? | Clarify transactions or account openings |
| customer | Show my overdue EMIs as of 2026-01-31 | 6,000 remaining |
| customer2 | Show my joint account balance | 45,000 |
| traveler | How many confirmed bookings in January 2026? | 2 |
| librarian | How many open checkouts in January 2026? | 3 after the upload below |

### Ask a follow-up

Sign in as **employee** with banking v1. Ask **How many loans did we issue in January 2026?** The answer is **4**. Below the table choose **Ask a follow-up**, select **What about February?** and send it. The answer is **1**. Choose **Ask a follow-up** again and send **Break that down by loan type.** The result is **AUTO, 1** for February 2026. The question area shows which report and period you are refining. Choose **Start a new question** to leave that context.

| Login | Start with | Then ask | Expected result |
|---|---|---|---|
| employee | What was the total deposit amount in January 2026? | What about February? | 750 |
| customer | Show my loans | Only credit card loans. | One permitted card loan |
| traveler | How many confirmed bookings in January 2026? | What about February? | 1 |
| librarian | How many open checkouts in January 2026? | Break that down by channel. | DESK 2 and KIOSK 1 after library onboarding |

Offline mode shows the button when a matching follow-up recording exists. Live mode uses the same catalog-driven interpretation and validation for a newly onboarded domain. A follow-up can change the calendar period, change a supported as-of date, add an authorized grouping or narrow a category. Existing metric, operation, filters, detail fields and ranking stay fixed. Start a new question for a different report. References to earlier rows such as “open the second one” have no stored result to resolve.

The server retains one validated intent per conversation in RAM. It checks the authenticated scope, browser session and active catalog again on every turn. A bare month can inherit the year from an interval contained in one year. Unknown, expired, busy or superseded IDs and ownership mismatches return `409 CONVERSATION_UNAVAILABLE`. Refreshing drops the browser's handle. The server expires entries after 15 minutes since the last success or evicts the oldest idle entry at capacity.

Set `CONVERSATION_MAX_ENTRIES=256` and `CONVERSATION_TTL_SECONDS=900` in the private `.env` to change these defaults. Set either value to zero to disable follow-ups independently of plan caching. The [turn lifecycle](docs/LLD.md#structured-conversation-memory) covers failures and concurrent submissions.

### When a follow-up needs a join

Sign in as **employee** on banking v1. Use **Ask a follow-up** for the second and third questions. Open **Generated SQL and parameters** after each answer.

| Question | Report SQL | Branch 10 result |
|---|---|---:|
| What was the total deposit amount in January 2026? | Sum posted rows in `deposits` | ₹20,000 |
| Only savings accounts. | Join `deposits` to `accounts` on both `bank_id` and `account_id`, then filter by account type | ₹15,000 |
| What about February? | Keep the join and savings filter. Change the date range to February 2026 | ₹750 |

January includes two posted savings transactions worth ₹10,000 and ₹5,000 plus a ₹5,000 fixed-deposit transaction. Filtering to savings drops the fixed deposit. The ₹9,000 reversal stays excluded. Joint ownership does not duplicate either posted transaction. Both account holders see the same ₹15,000 on the savings report. An employee in branch 20 sees ₹0 for that refinement.

[View the follow-up screen](docs/follow-up.png) · [Inspect the joined report](docs/joined-follow-up.png) · [Trace the validation rules](docs/LLD.md#how-a-follow-up-adds-a-join)

For a three-table example ask **Did we meet our loan target in January 2026?** The branch report joins `branches`, `loans` and `monthly_targets`. The January actual and goal are both 4. Follow up with **What about February?** to see one loan and a missing target. The app leaves the percentage and outcome unavailable. A separate **customer** example, **Show my overdue EMIs as of 2026-01-31**, joins `installments`, `loans` and `emi_payments`.

### See automatic caching in action

No example questions are required when onboarding a domain. After a successful query, the app can reuse a validated interpretation. It stores plans in memory, with no separate vector database or administrator-maintained list of cache questions. Every result comes from a fresh database read.

As **employee**, use the banking v1 demo and ask these questions in order.

| Question | UI and result | Logical chat stages |
|---|---|---:|
| What was the total principal issued in January 2026? | New plan, 920000 | 1 |
| What was the total disbursed value in January 2026? | **Semantic match**, 920000 | 0 |
| Repeat the second question exactly | **Plan reused**, 920000 | 0 |

An **intent match** means a fresh interpretation matched an earlier validated plan. It still takes one interpretation. Every path recompiles the SQL and reads fresh rows.

`execution.modelCalls` counts logical stages including local replay. Search, lookup and a final intent can take three HTTP requests before retries. Remote embeddings are counted separately.

The cache is scoped to the authenticated user, role, tenant, customer or unit, domain, active metadata version, UTC date and model mode. Exact and semantic hits still pass all authorization, query validation and execution checks. The next question reads the newly published version. Restarting clears memory. Follow-ups skip similarity matching and embeddings. Exact and validated intent lookups additionally require the same conversation and previous intent.

```dotenv
PLAN_CACHE_MAX_ENTRIES=256
PLAN_CACHE_TTL_SECONDS=900
SEMANTIC_CACHE_ENABLED=true
INTENT_CACHE_ENABLED=true
SEMANTIC_CACHE_PROVIDER=local
SEMANTIC_CACHE_MIN_SIMILARITY=0.86
```

Use the two independent flags to disable either feature. Set both to `false` to keep exact matching only, or set either numeric plan limit to zero to disable all caching. Edit `.env` and restart the Mac live launcher or recreate the Docker app. Remote embedding in live mode requires `SEMANTIC_CACHE_PROVIDER=remote`, `EMBEDDING_URL`, `EMBEDDING_MODEL` and a dedicated `EMBEDDING_KEY` for nonlocal hosts. An embedding failure skips semantic matching and leaves intent reuse available. The [question flow](docs/QUESTION-FLOW.md) explains the optional embedding provider and [domain onboarding](docs/ADMIN-ONBOARDING.md) explains how existing catalogs work.

## 4. Publish another domain

1. Sign out and open [Domain onboarding](http://127.0.0.1:8080/login.html) as **admin** using `ADMIN_PASSWORD`.
2. Click **Choose file**, select [samples/library-v1.json](samples/library-v1.json), review the preview and click **Publish catalog**.
3. Sign out and sign in as **librarian** using `LIBRARIAN_PASSWORD`. Ask **Break down open checkouts in January 2026 by channel**. The expected counts for network 9, site 31 are DESK 2 and KIOSK 1.
4. To see a definition change, publish [banking v2](samples/banking-v2.json). The employee's January loan count changes from 4 to 3 because v2 excludes card loans. A new publication takes effect on the next question without a restart.

The library demo already has [tables, grants and row policies](db/init/07-library.sql), [server approvals](config/approvals.json) and a [scope mapping](db/init/08-identities.sql). For another domain, the operator prepares those controls and extends `identity_store.scope_targets` to return eligible domain, role, tenant and subject or unit IDs. The login service uses the same Java code for every domain. An administrator can then [create users](#create-a-login-without-restarting) for existing targets.

The publisher checks catalog JSON against the approved limits and physical schema. Publishing saves an immutable JSONB version and advances the active version in a single transaction. Duplicate or stale versions return HTTP 409. To correct a definition, publish a higher version. A catalog upload cannot create users, grant database privileges or select an arbitrary connection.

## What goes to the model

The server supplies a screened question, permitted metadata through tools and an optional validated prior intent. Database result rows, credentials, identity values and SQL stay outside the interpretation prompt. Remote embedding mode sends the screened question to the embedding provider. External MCP callers receive authorized result rows and control where they send them.

The app keeps credentials, login scope IDs and result rows out of model prompts. Keep private data out of questions and catalog descriptions. The supported operations cover permitted details, counts, sums, groupings and bounded calculations described by metadata. The validator accepts a restricted, single PostgreSQL SELECT. Arbitrary SQL, nested queries and unrestricted free-text filters are outside this assignment. A new domain using the supported operations needs no Java business templates.

## 5. Call the API

Command-line clients can still use stateless HTTP Basic. `curl` prompts for the password. Send `domainId` and `question` for a new report. The server derives the role and row scope from the login.

```sh
curl -sS -u employee http://127.0.0.1:8080/api/questions/context
curl -sS -u customer http://127.0.0.1:8080/api/questions/overview

curl -sS -u employee -H 'Content-Type: application/json' \
  -H 'X-Requested-With: XMLHttpRequest' \
  --data '{"domainId":"banking","question":"How many home loans were issued in January 2026?"}' \
  http://127.0.0.1:8080/api/questions
```

On the original banking v1 fixtures, the last request returns one row containing `2`. See the [HTTP contracts and error codes](docs/LLD.md#http-contracts-and-identity) and compare a [full answer](docs/example-response.json) with its [exact repeat](docs/cache-hit-response.json).

For a follow-up, use the same authenticated login and send the latest successful `conversationId` in the JSON body of `POST /api/questions`. Replace the placeholder below. With the preceding home-loan query, February returns **0** because the existing HOME filter is preserved.

```json
{
  "domainId": "banking",
  "question": "What about February?",
  "conversationId": "<latest server-issued UUID>"
}
```

Each success rotates the ID. A refusal, clarification or failed query leaves the last valid ID available until expiry. An initial clarification has no saved intent, so restate the complete question with the missing detail. Use `requestId` for log correlation. The conversation ID is separate and should stay private.

### Administrator login API

The same [login management API](docs/AUTHENTICATION.md) powers **Manage logins**. Only an administrator may call these endpoints. Keep passwords out of URLs, command history and logs.

| Request | Purpose |
|---|---|
| `GET /api/admin/access-options` | List approved domain and role pairs and the required scope type. |
| `POST /api/admin/users` | Create a question login with `username`, `password`, `domainId`, `role`, `tenantId` and exactly one of `subjectId` or `unitId`. |
| `POST /api/admin/users/{username}/status` | Send `{"enabled":false}` to disable or `{"enabled":true}` to enable. |
| `POST /api/admin/users/{username}/password` | Supply a new `password` in the JSON body to replace the existing hash. |

## Evaluation evidence

Start with the [rubric and demonstration checklist](docs/EVALUATION.md). From the project root, run `python3 docs/check_evidence.py` to compare all 30 saved responses against the expected decisions, rows, supporting metadata and score calculations. Run `python3 -B docs/test_check_evidence.py` to confirm the checker rejects deliberately altered answers. Run `./test-docker.sh` to exercise the application and a fresh database. Both checks work without a provider key.

| Focus | What to inspect |
|---|---|
| Reusable architecture | [Onboard the library catalog](#4-publish-another-domain) and run a question through the same API. The schema and policies must already exist. |
| SQL correctness | [Reference SQL tests](src/test/java/com/example/texttosql/service/question/SafeQueryExecutorTest.java) and [HTTP tests](src/test/java/com/example/texttosql/controller/QuestionsHttpTest.java) independently compare normalized result rows with the same expected values. |
| Security | The [SQL guard](src/main/java/com/example/texttosql/service/question/SqlGuard.java) checks the proposed query. The [reporting role](db/init/06-question-reader.sql) enforces row scope. Cross-bank tests reuse the same local identifiers. |
| Metadata grounding | [Banking v1](samples/banking-v1.json) defines nine business rules. The tests check the exact tables, joins and definitions used by each completed example and the clarification for ambiguous deposits. |
| Scoring | The [score formulas](docs/LLD.md#what-the-scores-measure) explain why clarification scores 0.30 and the branch 20 missing-target example scores 0.73 for relevance. Scores describe checks and coverage, without a calibrated probability of correctness. |
| Testing | The [verification record](docs/VERIFICATION.md#banking-domain-checks) covers 28 banking cases, one travel case and separate database checks. Run the full suite with `./test-docker.sh`. |

## 6. Test and troubleshoot

| Symptom | Check |
|---|---|
| `422 QUERY_TOO_EXPENSIVE` | Narrow the time range or simplify the report. The [operator settings](docs/QUERY-MCP.md#operator-settings) explain all plan limits. |
| `429 QUERY_BUSY` or `QUERY_RATE_LIMIT` | Wait for active work to finish or the rolling minute to advance. Cached reads count too. |
| Sign-in fails | Confirm the correct Mac or Docker instance and the current password. For question logins, ask the administrator to verify the assignment, enable the account if appropriate or reset its password. |
| A login disappears after upgrading | Review any custom login from the previous configuration. Use **Manage logins** to provision it against the correct existing target. |
| A signed-in request loses access | Sign in again after a password or assignment change. Check whether the login was disabled or its referenced subject or unit was removed. |
| `503 MODEL_NOT_CONFIGURED` | Choose offline mode or supply both live model settings and any required key. Recreate the app. |
| `422 UNSUPPORTED` | Check the active catalog, allowed tables and role-specific business rules. For example, banking v1 employees can count loans, but lack a branch customer-count metric. |
| `429 MODEL_QUOTA_EXHAUSTED` | Gemini reported a daily limit. Wait until the quota resets. A timeout increase cannot change the limit. |
| `502 MODEL_ERROR` | Check provider availability, endpoint, key and JSON output support. After exhausted retries, wait for the configured open interval before trying again. |
| `409 CONVERSATION_UNAVAILABLE` | Start a fresh question. Check for an expired or previously used ID, a changed login or a new catalog version. |
| `409 NO_ACTIVE_CATALOG` | Publish a catalog for the login’s assigned domain. Library is a manual upload. |
| The results differ from an example | Check the current user, active version, date range, mode and row scope. A new banking version changes the meaning of issued loans. |
| The application is unreachable | Check the printed port and `GET /actuator/health/readiness`. Confirm the identity migration ran and `AUTH_DB_PASSWORD` matches the database. A ready app can still have an unavailable model. |

Run the test suite, inspect logs or stop the demo with the corresponding command below. Press Ctrl+C to exit the log viewer.

```sh
./test-docker.sh
docker compose logs -f app
docker compose down
```

The test script uses a separate temporary PostgreSQL project. Normal shutdown retains the demo database. Java 17 users can run `./mvnw test` locally. Without the database test settings, database-dependent cases are skipped. The Docker database port is internal to its Compose network.

For each local integration run, use a fresh disposable database initialized with all eight scripts in order and distinct `APP_DB_PASSWORD`, `QUERY_DB_PASSWORD` and `AUTH_DB_PASSWORD` values. Set `TEST_DB_URL`, `TEST_DB_USER=catalog_publisher`, `TEST_DB_PASSWORD` (the publisher credential), `QUERY_DB_PASSWORD` and `AUTH_DB_PASSWORD` for the tests. The test process generates a new login password unless you set `TEST_LOGIN_PASSWORD`. Never point the suite at a persistent demo or production database.
