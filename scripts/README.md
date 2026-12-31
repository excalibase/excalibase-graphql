# Scripts Directory

Sample data, helper scripts and checks used by the Makefile, the Docker stacks and CI. To run the tests, use the
Makefile (`make help`); see [Testing](../docs/testing.md).

## Sample data (loaded by the Docker stacks)

- **`initdb.sql`** - PostgreSQL sample data for the `hana` schema: users, posts, comments, tasks, customer, orders,
  products, order_items, wallets, `enhanced_types`, views, tracked-function examples and the `rls_orders` table.
  Loaded by `docker-compose.yml` on first start.
- **`initdb-complex-domain.sql`**, **`initdb-ecommerce.sql`**, **`initdb-kanban.sql`**, **`initdb-clinic.sql`** -
  further PostgreSQL schemas (`complex`, `shopify`, `kanban`, `clinic`) loaded by the same stack.
- **`mysql-initdb.sql`** - MySQL sample data, loaded by `docker-compose.mysql.yml`.
- **`sample-queries.md`** - GraphQL query examples with curl commands for manual testing.

## Benchmarks

- **`docker-compose.benchmark.yml`**, **`benchmark-initdb.sql`** - a stack with a large dataset (`make benchmark`).
- **`e2e-benchmark.sh`** - the queries run against that stack (`make benchmark-test-only`).
- **`k6-benchmark.js`**, **`run-k6-benchmark.sh`** - k6 load test (`./scripts/run-k6-benchmark.sh quick` or `full`).
- **`benchmark-sequential.sh`** - runs the benchmarks one after another and writes reports.

## Checks used in development and CI

- **`presonar.sh`**, **`presonar/`** - style and code-quality pre-check of the lines a branch changed.
- **`sonar-local.sh`** - a local SonarQube that mirrors the SonarCloud setup.
- **`image_digests.py`** - keeps the digests of pinned base images current (`--check`, `--write`).
- **`unpinned_images.py`**, **`unpinned-images-baseline.txt`** - fail when an image reference is neither pinned by digest nor
  an exact version.
- **`quickstart-smoke.sh`** - runs the README quickstart as a new visitor would.
- **`ci/`** - helpers CI calls: test sharding, Maven retries, release-tag guard and image pre-pulls.

## Legacy

- **`start.sh`**, **`start-e2e.sh`** - older wrappers around the end-to-end run. Use `make e2e` instead.

## Usage

```bash
# Build the image, start the stack, run the end-to-end suites, clean up
make e2e

# Start a development stack and keep it running
make dev

# Run the suites against a running stack
make test-only

# Stop the stack and remove its volumes
make clean

# All targets
make help
```

## How the pieces fit

1. `docker-compose.yml` defines the services: engine, PostgreSQL, NATS, the watcher, a mock control plane, the auth
   service and GraphiQL.
2. The `initdb*.sql` files initialize PostgreSQL with sample data.
3. The Jest suites in `e2e/` call the engine over HTTP and WebSocket.
4. The `Makefile` runs these steps in order and adds the observability stack (`make up`).
