# Getting Started

Excalibase GraphQL generates a full GraphQL API from your database schema — no code required.

## Choose Your Backend

**PostgreSQL** — full feature set (http://localhost:10000/{projectId}/graphql; the sample project is `e2e-test`):
```bash
docker compose up -d
# Starts: postgres + nats + excalibase-watcher + mock control plane + excalibase-auth + excalibase-graphql + graphiql
```
JSON/JSONB, arrays, network types, composite types, domain types, views, materialized views, tracked functions, real-time subscriptions (via [excalibase-watcher](https://github.com/excalibase/excalibase-watcher) + NATS), Row-Level Security.

**MySQL** — (http://localhost:10001/{projectId}/graphql; the sample project is `e2e-test`):
```bash
docker compose -f docker-compose.mysql.yml up -d
```
CRUD, ENUM/JSON types, views, FK relationships, permissions; realtime for one configured database, [not yet for multi-tenant projects](../features/subscriptions.md#mysql). MySQL is in Alpha.

## Key Concepts

### Everything is auto-generated

Excalibase reads your database schema at startup and builds the GraphQL schema automatically. Tables become query/mutation types, foreign keys become relationship fields, tracked functions become query or mutation fields, views become read-only query fields.

### Include FK columns for relationships

When traversing a relationship, you must include the foreign key column in your selection — the resolver reads that value to fetch the related row:

```graphql
{
  hanaOrders {
    order_id
    customer_id     # ← required for relationship to work
    hanaCustomer {
      first_name
      last_name
    }
  }
}
```

### Functions return table rows

A tracked function returns rows of its return table, shaped like a read of that table. Procedures
are not exposed. See [Functions](../features/functions.md).

### orderBy syntax differs between backends

- **PostgreSQL**: enum value — `orderBy: { column: ASC }`
- **MySQL**: string value — `orderBy: { column: "ASC" }`

## What's in the Sample Data

The Docker stacks initialize with tables, views, functions, and seed data. See the [Installation Guide](../quick-start.md) for the full list.

## Next Steps

- [Installation Guide →](../quick-start.md) — Docker setup, native binary, local dev
- [API Reference →](../graphql/index.md) — full schema documentation
- [Filtering →](../graphql/filtering.md) — filter operators and examples
