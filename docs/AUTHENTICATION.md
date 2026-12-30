# Database-backed sign-in and role access

[Run locally](../README.md#create-a-login-without-restarting) · [Architecture](HLD.md) · [Implementation](LLD.md#http-contracts-and-identity) · [API contract](openapi.json)

A business record and permission to sign in are separate decisions. Creating a customer makes their ID eligible for a login. An administrator verifies the person's identity and links a new login to that ID. The user can then sign in immediately. No user-specific file edit, catalog upload or application restart is needed.

## Try a new customer

1. Sign in as **admin** and choose **Manage logins**.
2. Choose **Create login**. Use an unused username such as `customer3` and select **banking · CUSTOMER**. Enter tenant **1** and subject **103**. Use a unique password of at least 12 characters and at most 72 UTF-8 bytes.
3. Sign in as that user in a private browser window. The demo overview shows one current account with ₹78,000 and loans of ₹240,000 and ₹400,000. Another customer with the same name has a different ID and different balances.
4. In the admin window disable the login. Refresh the customer window to test revocation. Enable the account, sign in again and reset its password. The previous password and session no longer work.

[View the administrator form](manage-logins.png) · [Mobile view](manage-logins-mobile.png)

### Where each decision comes from

| Decision | Source of authority |
|---|---|
| Who is signing in? | [PostgreSQL accounts](../db/init/08-identities.sql) store a globally unique username, a salted BCrypt hash, enabled status and a revision UUID. |
| What role does the person have? | Each question account stores one `role`, `domain_id`, `tenant_id` and exactly one of `subject_id` or `unit_id`. The administrator has no data scope. |
| Can this target be assigned? | [SourcePolicy](../src/main/java/com/example/texttosql/security/SourcePolicy.java) checks the server-approved role and claim type. A PostgreSQL trigger checks the role, tenant and ID together against `identity_store.scope_targets`. |
| Which endpoints can the user call? | [Spring Security](../src/main/java/com/example/texttosql/config/SecurityConfig.java) grants question logins `ROLE_<role>` and `ASK`. Only the platform administrator has `ROLE_ADMIN`. |
| Which questions and rows are allowed? | The active catalog limits operations, columns, joins and groupings within deployment approvals. The validated SQL runs as `question_reader` with transaction-local scope and row-level security. |

For example, the database stores `EMPLOYEE` for the bank employee, while the banking metadata defines which aggregates that role may ask for. Assigning the same role to two branches gives each employee a different set of rows. A catalog cannot create users. Credentials, revision IDs and login scope values stay out of model prompts.

## Authentication sequence

[Open the sequence diagram](diagrams/authentication.svg)

```mermaid
sequenceDiagram
    participant A as Admin
    participant S as Spring Boot
    participant I as Identity database
    participant U as User
    A->>S: Create a scoped login
    S->>S: Check admin, approved role and scope type
    S->>I: Insert scope and BCrypt hash
    I->>I: Verify the target belongs to the tenant
    I-->>S: Commit the new login
    S-->>A: 201 Created
    U->>S: Sign in with username and password
    S->>I: Look up enabled account and current target
    I-->>S: Hash, role, scope and revision
    S->>S: Match BCrypt and assign authorities
    S-->>U: Rotate session ID and issue cookie
    A->>S: Disable login or reset password
    S->>I: Update account and rotate revision
    U->>S: Ask a question with earlier session
    S->>I: Verify enabled, target and revision
    I-->>S: Session is stale
    S-->>U: 401 Sign in again
```

[QuestionUsers](../src/main/java/com/example/texttosql/security/QuestionUsers.java) implements Spring's `UserDetailsService`. Both browser form login and stateless HTTP Basic read the directory. Unknown, disabled and invalid logins receive a generic credential error. Spring removes the hash from the authenticated principal after verification. The browser receives an HttpOnly session cookie and a fresh CSRF token through `GET /api/session`.

[SessionRevisionFilter](../src/main/java/com/example/texttosql/security/SessionRevisionFilter.java) checks authenticated browser requests against PostgreSQL except for `POST /logout`. Sign-out requires a valid CSRF token and clears the session locally. The query checks the enabled flag, existence of the target and the revision. It fetches no password. A stale session is invalidated before the controller runs. The public session endpoint reports signed out. An identity store failure during this check or sign-in returns HTTP 503 with a generic message. Incorrect credentials return HTTP 401. HTTP Basic authenticates afresh on every call.

Every account update rotates the revision. A disable followed by re-enable cannot restore an earlier session. The server includes the revision in the plan-cache and conversation ownership digests, including for scripts without cookies. Revocation takes effect on subsequent requests. It cannot retract an answer already shown or cancel an in-flight query.

## Administrator API

The browser sends the session cookie and `X-CSRF-TOKEN` on writes. Non-browser scripts use HTTP Basic with `X-Requested-With: XMLHttpRequest` on POST. Use HTTPS outside the loopback demo. Send credentials through a protected client and avoid command history or logs.

| Method and route | Input | Success |
|---|---|---|
| `GET /api/admin/access-options` | None | 200 and an array of approved domain, role and scope types |
| `POST /api/admin/users` | Username, password, domain, role, tenant and exactly one scope ID | 201 |
| `POST /api/admin/users/{username}/status` | `{"enabled":false}` or `{"enabled":true}` | 204 |
| `POST /api/admin/users/{username}/password` | JSON object containing only the new `password` | 204 |

The following is the shape of a create request. Substitute a unique secret through the client at runtime.

```json
{
  "username": "customer3",
  "password": "<secret>",
  "domainId": "banking",
  "role": "CUSTOMER",
  "tenantId": 1,
  "subjectId": 103
}
```

Use a lowercase letter followed by up to 30 lowercase letters or digits for a username. IDs are positive 64-bit integers. A unit-scoped role uses `unitId` in place of `subjectId`. Requests are limited to 8 KiB. Unknown fields, duplicate keys and malformed payloads fail with 400. Missing credentials produce 401. Insufficient authority or an unapproved scope produces 403. A missing login returns 404 and duplicate names return 409. A bad password or nonexistent scope target returns 422. No write response contains a password or hash.

## First start, upgrades and recovery

- The [owner migration](../db/init/08-identities.sql) creates a private schema and a separate `identity_service` database login. [IdentityStore](../src/main/java/com/example/texttosql/repository/IdentityStore.java) uses a private pool with parameterized SQL. The reporting and catalog connections cannot read credentials. The identity role can check the scoped ID view and cannot directly read business or catalog tables.
- [IdentityBootstrap](../src/main/java/com/example/texttosql/config/IdentityBootstrap.java) creates the first administrator from `ADMIN_PASSWORD`. When enabled, `AUTH_SEED_DEMO` adds [packaged examples](../config/demo-users.json) with supplied passwords in the same transaction. Missing example passwords skip those accounts. Once the admin row exists, restarts skip the seed. Changing a launcher variable does not reset a password.
- [Upgrade instructions](../README.md#initial-passwords-and-database-credentials) cover existing demo volumes. Review any custom login assignments from earlier releases and provision them in the admin screen. The legacy banking-only `bank_auth.app_users` table has no authentication role.
- The application cannot change the administrator or grant a second administrator. For recovery, a trusted database owner can replace the admin hash using a protected, parameterized maintenance connection and a freshly generated BCrypt hash. The revision trigger invalidates prior sessions. Never put a plaintext password in SQL.
- To change a person's scope, disable the old account and provision a new login after verifying the target. Direct changes to role and scope are reserved to the database owner. Retire affected logins before removing or reusing business IDs. Invalid targets fail login and session checks.

## Add a domain

The deployment owner defines approved roles in [approvals.json](../config/approvals.json) using `subjectId` or `unitId` and supplies tenant-aware row policies. Extend the owner-controlled `identity_store.scope_targets` view with a projection of valid IDs for each role. The view returns only `domain_id`, `role`, `tenant_id`, `subject_id` and `unit_id`. Use a stable membership table for account eligibility. The [sample migration](../db/init/08-identities.sql) demonstrates subjects in two schemas and units in two schemas. The library fixture uses distinct network and site IDs from its books because it lacks a separate sites table.

Restart to load changed deployment approvals. The admin can then publish a compatible catalog and create logins while the application runs. Role names and business table mappings live in configuration and SQL. The same Java code handles all these domains.

This assignment supports one scope per login and one platform administrator. Enterprise SSO, MFA, self-service registration, automated identity proofing, login throttling and password recovery workflows are outside this demo. Use trusted identity management, TLS, rate limiting, audit retention and managed secrets before exposing it to real customers.
