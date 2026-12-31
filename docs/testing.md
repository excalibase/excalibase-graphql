# Testing

The engine is tested at three levels: unit and integration tests inside each Maven module, end-to-end suites that
run against the Docker stacks, and a browser test of the admin console. GitHub Actions runs all of them on every
pull request (`.github/workflows/ci.yml`, `e2e.yml`, `console-e2e.yml`).

## Unit and integration tests (Maven)

The tests are Java, written with **JUnit 5**, **AssertJ** and **Mockito**. Integration tests start their databases
with **Testcontainers**, so Docker must be running.

| Module | What its tests cover |
|---|---|
| `excalibase-graphql-starter` | SQL compilation, filters, mutations, permissions model, CDC |
| `excalibase-graphql-postgres` | PostgreSQL dialect: full-text and vector search, JSON filters, errors |
| `excalibase-graphql-mysql` | MySQL dialect and its filter capabilities |
| `excalibase-graphql-sqlite` | SQLite dialect |
| `excalibase-graphql-mongodb` | MongoDB and DocumentDB engine, permissions, REST |
| `excalibase-rest-api` | The PostgREST-style REST surface |
| `excalibase-rls-core`, `excalibase-rls-jdbc` | Permission evaluation and enforcement |
| `excalibase-graphql-api` | The HTTP server on real databases (PostgreSQL 16, MySQL 8.0 and 8.4, MongoDB 7): schema, queries, mutations, permissions, multi-tenant routing, multi-schema, realtime, error answers |

```bash
# Everything (from the repository root; needs Docker)
mvn test

# One module, with the modules it depends on
mvn -pl modules/excalibase-graphql-postgres -am test

# One test class
mvn -pl modules/excalibase-graphql-api -am test \
    -Dtest=SqlCompilerIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false
```

Test classes are named `*Test`, `Test*`, `*Tests` or `*TestCase`, and a class that is not abstract is run by Surefire.
Test SQL fixtures are under `src/test/resources` of each module.

### Coverage

JaCoCo writes its reports during `mvn verify` (`target/site/jacoco` per module and an aggregate report in
`modules/excalibase-graphql-api/target/site/jacoco-aggregate`). `scripts/presonar.sh --coverage <jacoco.xml>...`
checks the coverage of the lines a branch changed.

## End-to-end suites

The suites in `e2e/` are Jest tests that call a running stack over HTTP and WebSocket. The Makefile starts the stack,
runs the suite and cleans up.

| Command | What it runs |
|---|---|
| `make e2e` | Build the image, start the PostgreSQL stack (`docker-compose.yml`), run the PostgreSQL suites and the realtime suite, clean up |
| `make dev` / `make test-only` / `make clean` | Start the stack and keep it, run the suites against it, stop it |
| `make mysql-e2e` | The same for the MySQL stack (`docker-compose.mysql.yml`) |
| `make multi-tenant-e2e` | Several projects on one engine, each routed to its own database |
| `make study-cases-e2e` | The ecommerce, kanban and clinic sample domains |
| `make contracts-e2e` | The engine's wire behaviour as a black box: health, metrics, logs, tracing, HTTP, WebSocket, configuration and overload answers |
| `make postgres-e2e-native`, `make mysql-e2e-native`, `make multi-tenant-e2e-native`, `make study-cases-e2e-native`, `make contracts-e2e-native` | The same suites against the native image |
| `make subscription-test`, `make mysql-subscription-test` | Realtime (CDC) suites against a stack that is already running |

`make help` lists every target. The Jest files are `e2e/postgres.test.js`, `e2e/mysql.test.js`,
`e2e/subscription.test.js`, `e2e/complex-domain.test.js`, `e2e/ecommerce.test.js`, `e2e/kanban.test.js`,
`e2e/clinic.test.js` and `e2e/multi-tenant/multi-tenant.test.js`; `cd e2e && npm install && npm run test:postgres`
runs one of them against a running stack.

The sample data the stacks load is in `scripts/initdb*.sql` and `scripts/mysql-initdb.sql`; the permissions the
sample project `e2e-test` uses are served by a mock control plane from `e2e/wiremock`. A manual checklist for the
permission behaviour is in `e2e/RLS-QA-CHECKLIST.md`.

## Console browser test

`console-e2e/` holds a Playwright test of the admin console. It is not part of the Maven build: run
`npm ci && npm run browsers && npm test` in that directory.

## Continuous integration

- **`ci.yml`**: the Maven tests in parallel shards (`scripts/ci/test-shards.sh` assigns each class to a shard and
  checks that every class ran once), the style pre-check (`scripts/presonar.sh`), the image builds and the native build.
- **`e2e.yml`**: the end-to-end suites above, on the JVM image and on the native image.
- **`console-e2e.yml`**: the console browser test.
- **`quickstart.yml`**: runs the README quickstart as a new visitor would (`scripts/quickstart-smoke.sh`).
- **`images-pinned.yml`**: checks that base images are pinned by digest and not stale.
- **`docs.yml`**: builds and publishes these documents.

The build uses Java 25 (GraalVM 25 for the native image).

## Adding tests

1. Put a unit test next to the code in the module that owns it. Put a test that needs a real database in the module
   that owns the dialect (or in `excalibase-graphql-api` when it needs the whole server), and start the database with
   Testcontainers.
2. Test both sides of a behaviour: the request that is allowed and the one that is refused, and for permissions, the
   role that may and the role that may not.
3. Give a test a name that says what it checks. Run `scripts/presonar.sh` before you push.
4. For behaviour a client sees over HTTP across the whole stack, add a case to the matching Jest file in `e2e/`.
