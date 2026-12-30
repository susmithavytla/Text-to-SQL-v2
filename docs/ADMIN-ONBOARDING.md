# Admin onboarding one class at a time

Suppose you have a bank database with a `loans` table. A database can tell you that `disbursed_on` is a date. It cannot tell you whether a card loan counts toward a branch’s monthly target. An admin supplies that meaning in a catalog. The application checks it and saves a version that later question processing can use.

Start with [banking v1](../samples/banking-v1.json). Find the definition named `issued_loans`. Then compare [banking v2](../samples/banking-v2.json). Version 2 adds a filter to exclude card loans. No Java class contains an if-statement for that banking rule.

## 1. Write the behavior as a JUnit test

Open [CatalogServiceTest](../src/test/java/com/example/texttosql/service/catalog/CatalogServiceTest.java). Begin with `schemaMismatchCannotReachPersistence`. A short version of the test is below.

```java
@Test
void schemaMismatchCannotReachPersistence() throws IOException {
    var input = catalog("travel-v1");
    doThrow(CatalogException.invalid("tables", "Missing table"))
        .when(inspector).verify(input);

    assertThrows(CatalogException.class, () -> service.publish("admin", input));
    verifyNoInteractions(writer);
}
```

Read it in three steps.

1. **Arrange.** Load a real sample. Tell the simulated database inspector to report a missing table.
2. **Act.** Call the same publish method the controller uses.
3. **Assert.** Verify the exception and prove the writer was never called. An HTTP error alone would not prove the database was untouched.

This is test-driven development, or TDD. Write a test that exposes missing behavior, run it and observe the failure, implement the smallest useful change, then refactor with the test still passing. The [verification notes](VERIFICATION.md) show an actual failure and its fix.

## 2. Start Spring Boot

[PlatformApplication](../src/main/java/com/example/texttosql/PlatformApplication.java) contains the application's `main` method. `@SpringBootApplication` enables auto-configuration and tells Spring to discover components in this package and its children. One of those components is [JsonConfig](../src/main/java/com/example/texttosql/config/JsonConfig.java). Its `strictCatalogJson()` bean configures Jackson, the JSON library, to reject duplicate keys and unexpected fields in uploaded catalogs.

Spring creates the annotated controllers, services and repositories. When a class has one constructor, Spring supplies its parameters by type. For example, Spring creates a `CatalogService` and passes it to `DomainController`. You do not need to call `new CatalogService(...)` in the controller. In the JUnit test, we construct it ourselves so we can replace PostgreSQL with test doubles.

## 3. Follow the HTTP request

```text
Browser selects banking-v1.json
  GET /api/domains/banking   → look up the current version
Browser clicks Publish
  POST /api/domains          → send the complete JSON object
      RequestTrace           → attach a request ID
      SecurityConfig         → check the admin credentials
      DomainController       → decode the JSON into DomainCatalog
      CatalogService         → coordinate the checks below
          SourcePolicy       → authorize this publisher
          CatalogValidator   → check tables, keys, paths and grants
              RuleValidator  → check the business definitions
          SourcePolicy       → bound the requested access
          SchemaInspector    → compare against PostgreSQL
          CatalogWriter      → JdbcCatalogStore saves and activates
  201 Created                → return the committed version and request ID
```

The GET also passes through tracing and authentication. Loading a preview causes no publication. Only the explicit Publish action sends a POST.

| Class or file | What it does and why |
|---|---|
| [index.html](../src/main/resources/static/index.html), [app.js](../src/main/resources/static/app.js) and [styles.css](../src/main/resources/static/styles.css) | Display the pending catalog next to the current version. The UI can block an obvious duplicate. The server rechecks it because two publication requests can arrive at the same time. |
| [RequestTrace](../src/main/java/com/example/texttosql/web/RequestTrace.java) | A servlet filter executes before Spring Security. It creates a UUID, puts it in the response and the logging context, then removes the ID when the request ends. Reused server threads must not inherit an earlier ID. |
| [SecurityConfig](../src/main/java/com/example/texttosql/config/SecurityConfig.java) | Configures Spring Security. [QuestionUsers](../src/main/java/com/example/texttosql/security/QuestionUsers.java) loads the [database login](AUTHENTICATION.md), and Spring verifies its BCrypt hash. Catalog routes require ADMIN and question routes require ASK. Browser requests use the authenticated session and include a CSRF token on POST. Command-line Basic clients must send the custom request header on JSON POSTs. |
| [DomainController](../src/main/java/com/example/texttosql/controller/DomainController.java) | Maps HTTP verbs and paths to methods. It reads at most 1 MiB plus one detection byte, parses the body using JsonMapper and gets the caller’s name from Principal. The nested Publication record is the success response. |

## 4. Understand the Java records

[DomainCatalog](../src/main/java/com/example/texttosql/entity/DomainCatalog.java) is the Java shape of the uploaded JSON. Records give us a constructor, value equality and accessors. For example, `catalog.domain().id()` returns `banking`. Records are shallowly immutable, so the constructors also copy incoming collections.

| Nested record | One example |
|---|---|
| Domain | The registered ID and display name, such as banking and Retail banking. |
| Table | One entry such as loans with its ordered primary key and column list. |
| Column | The type, nullability, sensitivity and allowed values of a field. |
| Relationship | The two tables and matching key columns, in order. |
| BusinessDefinition | The meaning, synonyms, roles and calculation inputs for a measure such as issued_loans. |
| Filter | One condition. The v2 filter has column kind, operator NE and value CARD. |
| Security | The tenant key, claim, maximum row count and permitted roles. |
| Role | The role’s allowed operations, scope claim, table grants and grouping fields. |
| Grant | A table, the column that owns its rows and any relationships needed to reach that column. |

The `Boolean` fields distinguish a missing flag from an explicit false. An omitted primitive version fails during strict JSON binding. A version of 0 is a valid Java integer and fails the positive-version business check later.

## 5. Coordinate the checks

Look at [CatalogService.publish](../src/main/java/com/example/texttosql/service/catalog/CatalogService.java). The core path is short on purpose.

```java
policy.authorize(actor, id);
validator.validate(catalog);
policy.verify(catalog);
inspector.verify(catalog);
writer.publish(catalog);
```

A failure ends the call. The remaining lines do not run. Each step answers a different question.

**May this person publish here?** [SourcePolicy](../src/main/java/com/example/texttosql/security/SourcePolicy.java) reads the operator’s [approval file](../config/approvals.json). Its first check authorizes the admin and domain. Its second check compares the requested source, schema, columns, required sensitive flags, role grants and scope paths with that file. Otherwise, an upload could declare its own permissions.

**Does the JSON agree with itself?** [CatalogValidator](../src/main/java/com/example/texttosql/validation/CatalogValidator.java) builds lookup maps, checks unique names, fields and ordered key pairs, then follows the scope path for each role. An account holder may have a path to a joint account. That path cannot grant the other holder’s private loans.

**Do the business definitions make sense structurally?** [RuleValidator](../src/main/java/com/example/texttosql/validation/RuleValidator.java) checks typed filters, allowed values, supported measures, permitted tables, connected joins and dependencies. A rule that depends on itself cannot be resolved. The validator rejects cycles even when each referenced name exists. It is created per validation because its lookup maps belong to one upload.

**Does the database agree?** [SchemaInspector](../src/main/java/com/example/texttosql/repository/SchemaInspector.java) queries PostgreSQL’s system catalogs through Spring JDBC. Its internal PhysicalColumn and ForeignKey records describe what actually exists. Matching two independent column names is insufficient. The complete ordered key must match a real constraint.

```text
loans      (bank_id, borrower_id)
                   ↓
customers  (bank_id, customer_id)
```

This is why we can keep the name `borrower_id`. A join on the customer number alone could mix customers from different banks. The inspector reads metadata without selecting any customer or loan row.

### Designing a report the validator can approve

Publication checks the catalog structure. The [query planner](../src/main/java/com/example/texttosql/service/question/QueryPlan.java) also checks each requested combination. Before rollout, test a known result and a boundary case for each new definition.

| Report | What to declare |
|---|---|
| Counts, sums and rankings | Set `grain` to the base table's ordered primary key. List the permitted many-to-one paths in the metric's `joins`. Give aggregate-only roles the required `allowedGroupings`. Joining a second collection could multiply each fact. |
| Target achievement | Map each component in `numerators` to a source aggregation. Within a ratio, `COUNT` counts dated records and both `SUM` and `COUNT_OR_SUM` sum `valueColumn`. Use a separate `COUNT` definition when the same source also needs a count target. |
| Balance at a date | Make the event table a direct child of the balance table. Each needs exactly one visible `NUMERIC` measure. Set the event status, date and cutoff comparison. The planner rejects additional filters on the event table so a model cannot exclude eligible events. A classification such as `overdue` depends on one temporal rule and adds its own date and balance comparisons. |

For [banking v1](../samples/banking-v1.json), the target and the source both lead to a branch. The branch key, period start and metric identify one target. Test the deposit target with the path through accounts and deposits alone. Adding the loans path would repeat deposits for every matching loan. See the [SQL checks](LLD.md#from-model-output-to-approved-sql).

## 6. Make the version change atomic

[CatalogReader](../src/main/java/com/example/texttosql/repository/CatalogReader.java) exposes `active(domainId)`. [CatalogWriter](../src/main/java/com/example/texttosql/repository/CatalogWriter.java) exposes `publish(catalog)`. The two interfaces let the question service depend only on the read operation. [JdbcCatalogStore](../src/main/java/com/example/texttosql/repository/JdbcCatalogStore.java) is the one Spring bean implementing both.

Open [01-registry.sql](../db/init/01-registry.sql) and read the two tables alongside the store. One insertion writes the JSON to `domain_versions`. PostgreSQL derives its key from the JSON. A conditional upsert advances `active_domains` only when the proposed version is greater. Both actions use one transaction. If the active row was not changed, the store throws a conflict and rolls back the history insert too.

| Action | History for banking | Active version | HTTP result |
|---|---|---|---|
| Publish v1 | 1 | 1 | 201 |
| Publish v2 | 1, 2 | 2 | 201 |
| Republish v1 | 1, 2 | 2 | 409 |
| Submit v3 with a broken join | 1, 2 | 2 | 422 |

If two requests publish the same version concurrently, the unique key lets only one win. [PostgresCatalogTest](../src/test/java/com/example/texttosql/repository/PostgresCatalogTest.java) exercises the race with two threads against a real database. A separate test publishes v2 first, then tries v1 and proves the failed insertion leaves no new history row.

## 7. See how failures become responses

[CatalogException](../src/main/java/com/example/texttosql/exception/CatalogException.java) carries a safe status, code, field path and explanation. [ApiErrors](../src/main/java/com/example/texttosql/exception/ApiErrors.java) is shared Spring controller advice. It turns failures into an ErrorBody with the request ID. Database internals stay out of the browser.

To practice, copy banking v2, set version to 3 and remove bank_id from the first relationship’s fromColumns list. Publish that file. The server should report HTTP 422 at `relationships[0]`. Check the active version again. It should still be 2.

Read [OnboardingHttpTest](../src/test/java/com/example/texttosql/controller/OnboardingHttpTest.java) for actual HTTP calls, authentication, strict input errors, status codes, safe log capture and verification of the response ID. [CatalogValidatorTest](../src/test/java/com/example/texttosql/validation/CatalogValidatorTest.java) changes one JSON property per case so you can isolate a failing condition.

## 8. Debug your first request

Set `APP_LOG_LEVEL=DEBUG` in `.env`. Recreate the app with `docker compose up -d app`. Publish a catalog, copy the displayed request ID and filter `docker compose logs app` with `grep -F` and that ID. In IntelliJ, first put breakpoints on `CatalogService.publish` and `JdbcCatalogStore.publish` and debug `CatalogServiceTest` for the orchestration path. The service test replaces the writer with a mock. To step into the real JDBC method, debug `PostgresCatalogTest` with its dedicated database settings.

A successful banking upload follows this log sequence. Timestamps and thread names have been omitted.

```text
DomainController    Reading catalog bytes=<size>
SourcePolicy        Publisher authorized for domain=banking
CatalogService      Validating domain=banking version=1 actor=admin
RuleValidator       Checking business definitions and dependencies
SchemaInspector     Verified 11 tables and 14 relationships against PostgreSQL metadata
JdbcCatalogStore    Catalog version 1 selected as active
CatalogService      Activated domain=banking version=1 actor=admin tables=11 joins=14 definitions=9
RequestTrace        HTTP method=POST status=201
```

For a negative example, change a declared join column in a test copy and increment the version. The failed request stops before JdbcCatalogStore can publish.

## Caching a new domain

Publish the schema, relationships, business definitions and access policy as usual. Do not maintain lists of example questions. Existing terms and synonyms in the role-visible catalog help the system recognize equivalent metric names. Only use true synonyms for the same measure. A product, status or other subset that changes the result should be represented by a distinct metric or a filter.

A domain without synonyms can still reuse exact queries, equivalent calendar month spellings and previously validated SQL based on the structured intent. For example, a live chat model can map two completely different phrasings to the same table, operation, metric, fields, filters and interval. The cache checks the full interpretation after validation. Business definitions and permissions are specific to each domain.

Publishing a new version changes the cache namespace. Older stored versions remain immutable. The database reader ignores obsolete v2.2 question lists. Remove any such property from old JSON files before submitting a new version because strict uploads reject unknown fields.

[Automatic cache flow](QUESTION-FLOW.md) · [Verification](VERIFICATION.md)
