# Excalibase

**One schema. Two protocols.** Excalibase reads your database schema
(PostgreSQL, MySQL, or a declared MongoDB or DocumentDB collection set; SQLite is experimental, not supported yet) and exposes it through both **GraphQL** and **REST**. Each is
first-class — pick whichever fits your app, or use both from the same
project. Not sure? See [Choose Your Protocol →](choose-your-protocol.md).

## The same query, two ways

> **Routes are project-scoped.** Every endpoint begins with your `{projectId}` —
> `POST /{projectId}/graphql` and `GET /{projectId}/api/v1/{table}` — the single
> path segment your access token is scoped to. The examples below omit the
> `/{projectId}` prefix for brevity; prepend it to every path. There is no
> unscoped route.

**GraphQL:**

```graphql
{
  kanbanIssues(
    where: { status: { in: [todo, in_progress] } }
    orderBy: { id: DESC }
    limit: 10
  ) {
    id title status priority
  }
}
```

**REST:**

```bash
GET /api/v1/issues?status=in.(todo,in_progress)&order=id.desc&limit=10
Accept-Profile: kanban
```

Both hit the same compiled SQL, return the same rows, and share the same
auth + multi-schema routing. **Pick the protocol that fits the call site.**

---

## What you get

- **Queries** — list, filter, paginate, sort every table
- **Mutations** — create, update, delete, bulk create (GraphQL + REST)
- **Relationships** — foreign keys become GraphQL fields automatically
- **Tracked functions** — PostgreSQL functions exposed per role, rows filtered by the return table's permissions
- **Multi-Schema** — connect to multiple schemas simultaneously with automatic prefix naming
- **Real-time subscriptions** — live table-change events via
  [excalibase-watcher](https://github.com/excalibase/excalibase-watcher) + NATS (GraphQL)
- **API permissions** — Hasura-style per-role row and column rules
- **Per-project CORS** — each project's browser-origin allowlist, resolved from
  the URL path and enforced on GraphQL, REST and WebSocket upgrades
- **Typed filter inputs** — `IntFilterInput`, `FloatFilterInput`, `DateTimeFilterInput`,
  `BooleanFilterInput`, `JsonFilterInput`, per-enum `<EnumType>FilterInput`

---

## Supported Databases

| Database | Status | Version | Notes |
|----------|--------|---------|-------|
| **PostgreSQL** | ✅ Supported | 15+ | Full feature set. [Details](databases/postgresql.md) |
| **MySQL** | Alpha | 8.0 and 8.4 | CRUD, ENUM/JSON, views; realtime for one configured database, [not yet for multi-tenant projects](features/subscriptions.md#mysql). [Details](databases/mysql.md) |
| **SQLite** | Experimental, not supported yet | a database file | JVM images; no realtime, no multi-tenant mode. [Details](features/sqlite.md) |
| **MongoDB** and **DocumentDB** | ✅ Supported | MongoDB 7; DocumentDB | Declared collections; GraphQL and REST under the same permissions. [Details](databases/mongodb.md) |

What each database runs is in the [compatibility matrix](database-compatibility.md).

---

## Quick Start

**PostgreSQL** (port 10000; the sample project is `e2e-test`):
```bash
git clone https://github.com/excalibase/excalibase-graphql.git
cd excalibase-graphql
docker compose up -d
```

**MySQL** (port 10001; the sample project is `e2e-test`):
```bash
docker compose -f docker-compose.mysql.yml up -d
```

Then open your GraphQL client (or curl) and start querying:

```graphql
{ hanaCustomer(limit: 2) { customer_id first_name last_name } }
```

```bash
GET /e2e-test/api/v1/customer?limit=2
Accept-Profile: hana
```

---

## Pick your path

- **Using GraphQL** — typed queries, nested projection, co-fetch, subscriptions, schema introspection. [Start here →](graphql/index.md)
- **Using REST** — PostgREST-compatible endpoints, HTTP-cacheable GETs, `Range` pagination, curl-friendly. [Start here →](rest/index.md)
- **Help me decide** — feature matrix, tradeoff table, scenario-by-scenario recommendations. [Decision guide →](choose-your-protocol.md)

---

## Quick feature tour

### Filtering

```graphql
{
  hanaCustomer(
    where: {
      active: { eq: true },
      last_name: { startsWith: "S" },
      story_points: { gte: 5 }
    }
    orderBy: { last_name: ASC }
    limit: 10
  ) {
    customer_id first_name last_name email
  }
}
```

Available operators: `eq`, `neq`, `gt`, `gte`, `lt`, `lte`, `in`, `notIn`,
`isNull`, `isNotNull`, `contains`, `startsWith`, `endsWith`, `like`,
`ilike`, `regex`, `iregex`. JSON columns add `hasKey`, `hasKeys`,
`hasAnyKeys`, `contains`, `containedBy`. Enum columns get narrowed filter
types. See [GraphQL filtering →](graphql/filtering.md) or
[REST filtering →](rest/filtering.md).

### Full-text and vector search

Tables with a `tsvector` column get plain and Google-style search
automatically:

```graphql
{ kanbanIssues(where: { search_vec: { search: "stripe payment" } }) { id title } }
{ kanbanIssues(where: { search_vec: { webSearch: "stripe OR \"credit card\" -refund" } }) { id title } }
```

Tables with a `pgvector` column get a top-level `vector` argument for k-NN
similarity:

```graphql
{
  kanbanIssues(vector: {
    column: "embedding"
    near: [0.12, -0.34, 0.87]
    distance: "COSINE"
    limit: 5
  }) { id title }
}
```

Both are available through REST as well (`?col=plfts.term` /
`?col=wfts.term` for FTS, `?col=vector.{json}` for k-NN). See the
[Full-Text & Vector Search guide](features/search-and-vector.md).

### Mutations

```graphql
mutation {
  createHanaCustomer(input: { first_name: "Alice", last_name: "Smith", email: "alice@example.com" }) {
    customer_id
  }
}
```

```bash
POST /api/v1/customers
Content-Profile: public
Content-Type: application/json

{"first_name": "Alice", "last_name": "Smith", "email": "alice@example.com"}
```

See [GraphQL overview](graphql/index.md) and [REST mutations](rest/mutations.md).

### Aggregate queries (GraphQL only)

```graphql
{
  hanaOrdersAggregate {
    count
    sum { total_amount }
    avg { total_amount }
    min { total_amount }
    max { total_amount }
  }
}
```

REST has `Prefer: count=exact` for total row counts but no sum/avg/min/max
in one call — aggregate over the full set is a GraphQL-native feature.

### API permissions

Send a JWT — Excalibase verifies it, runs the request as the token's role and
applies that role's permissions: which tables exist, which rows and which
columns it sees:

```http
POST /{projectId}/graphql
Authorization: Bearer eyJhbGciOiJFUzI1NiJ9...
```

Both protocols, and realtime, apply the same permissions. See
[API permissions →](features/permissions.md).

---

## Native Binary

Excalibase also ships as a GraalVM native binary, for a fast start and a small
memory footprint. See [Which engine image?](deploy/engine-images.md):

```bash
docker pull excalibase/excalibase-graphql:native
```

---

## Tests

Unit and integration tests run against real databases (PostgreSQL, MySQL, SQLite, MongoDB) started
with Testcontainers, and end-to-end suites run against the Docker stacks on every change. See
[Testing](testing.md).

---

## Learn More

- [Choose Your Protocol →](choose-your-protocol.md) — when to pick GraphQL vs REST
- [GraphQL overview →](graphql/index.md) — queries, mutations, filtering, aggregates
- [REST overview →](rest/index.md) — endpoints, filters, mutations, pagination
- [Quick Start →](quick-start.md) — Docker setup, sample queries
- [MySQL Support →](features/mysql.md) — MySQL-specific guide
- [Functions →](features/functions.md) — tracked functions, per-role, filtered results
- [Full-Text & Vector Search →](features/search-and-vector.md) — FTS on `tsvector`, k-NN on pgvector
- [Real-Time Subscriptions →](features/subscriptions.md) — CDC setup
- [API permissions →](features/permissions.md) — per-role tables, rows and columns
- [Enhanced PostgreSQL Types →](features/enhanced-postgresql-types.md) — JSON, arrays, network types
- [MongoDB and DocumentDB →](databases/mongodb.md) — declared collections, permissions, REST
