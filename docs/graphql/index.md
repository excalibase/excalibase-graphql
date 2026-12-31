# API Reference

Excalibase GraphQL automatically generates a complete GraphQL schema from your database tables, views, and tracked functions. This page documents the shape of that schema.

Every route is under a project id, and a path without one is a 404. Replace `{projectId}` with your project (the sample stack uses `e2e-test`).

**Default endpoints:**
- PostgreSQL: `http://localhost:10000/{projectId}/graphql`
- MySQL: `http://localhost:10001/{projectId}/graphql`

---

## Schema Introspection

Explore the full auto-generated schema:

```graphql
{
  __schema {
    types {
      name
      fields { name type { name kind ofType { name } } }
    }
  }
}
```

Or check what mutations are available:

```graphql
{
  __type(name: "Mutation") {
    fields { name args { name type { name kind } } }
  }
}
```

---

## Several operations in one request

A request runs one operation. When the document holds several, `operationName` picks it:

```json
{ "query": "query Orders { ... } mutation Add { ... }", "operationName": "Orders" }
```

The others are not run, and not checked against permissions or limits. Fragments that only they use are left
out with them. The request is refused when a document
with several operations names none, when `operationName` matches no operation, or when two operations share a
name. The same holds for `subscribe` messages on the WebSocket.

## Queries

For every table and view, three query fields are generated:

| Field | Description |
|-------|-------------|
| `{schema}{Table}` | List with filtering, sorting, pagination |
| `{schema}{Table}Connection` | Cursor-based (Relay) pagination |
| `{schema}{Table}Aggregate` | Aggregate functions (count, sum, avg, min, max) |

### List Query

```graphql
{
  hanaCustomer(
    where: { active: { eq: true } }
    orderBy: { last_name: ASC }
    limit: 20
    offset: 0
  ) {
    customer_id
    first_name
    last_name
    email
  }
}
```

**Arguments:**

| Argument | Type | Description |
|----------|------|-------------|
| `where` | `{Table}WhereInput` | Filter conditions |
| `orderBy` | `{Table}OrderByInput` | Sort direction per column |
| `limit` | `Int` | Max rows to return |
| `offset` | `Int` | Rows to skip |

### Connection Query (Cursor Pagination)

```graphql
{
  hanaCustomerConnection(first: 10, after: "cursor_value") {
    edges {
      node {
        customer_id
        first_name
        last_name
      }
      cursor
    }
    pageInfo {
      hasNextPage
      hasPreviousPage
      startCursor
      endCursor
    }
    totalCount
  }
}
```

### Aggregate Query

PostgreSQL aggregate fields return nested per-column results over the numeric columns,
narrowed by the same `where` as the list field (introspection shows both):

```graphql
{
  hanaOrdersAggregate(where: { status: { eq: "paid" } }) {
    count
    sum { total_amount }
    avg { total_amount }
    min { total_amount }
    max { total_amount }
  }
}
```

An array relationship has the same aggregate under `<relationship>Aggregate`, over the related
rows, with its own `where` (Hasura's `<relationship>_aggregate`). It exists where the role is allowed
aggregations on the related table:

```graphql
{
  hanaCustomers {
    name
    hanaOrdersAggregate(where: { status: { eq: "paid" } }) { count sum { total_amount } }
  }
}
```

MySQL aggregate fields return flat scalars:

```graphql
{
  hanaOrdersAggregate {
    count
    sum
    avg
    min
    max
  }
}
```

---

## Mutations

For every table, the following mutations are generated:

| Mutation | Description |
|----------|-------------|
| `create{Schema}{Table}` | Insert one row |
| `createMany{Schema}{Table}` | Bulk insert |
| `update{Schema}{Table}` | Update the rows a `where` matches, returns them |
| `delete{Schema}{Table}` | Delete the rows a `where` matches, returns the deleted rows |
| `{schema}{FunctionName}` | Call a tracked `VOLATILE` function (see [Functions](../features/functions.md)) |

### Create

```graphql
mutation {
  createHanaCustomer(input: {
    first_name: "Alice"
    last_name: "Smith"
    email: "alice@example.com"
  }) {
    customer_id
    first_name
  }
}
```

### Bulk Create

```graphql
mutation {
  createManyHanaCustomer(inputs: [
    { first_name: "Bob", last_name: "Jones", email: "bob@example.com" }
    { first_name: "Carol", last_name: "White", email: "carol@example.com" }
  ]) {
    customer_id
    first_name
  }
}
```

### Update

Update takes a `where` filter and an `input` with the new values, and returns the rows it changed (a list).
It is the same on PostgreSQL, MySQL and SQLite:

```graphql
mutation {
  updateHanaCustomer(where: { customer_id: { eq: 1 } }, input: { email: "new@example.com" }) {
    customer_id
    email
  }
}
```

### Delete

Delete takes a `where` filter and returns every row it matched, so you can update your UI without a separate fetch.
Rows changed by a foreign key's `ON DELETE` rule are not returned: see
[Deleting a row other rows point to](../rest/mutations.md#deleting-a-row-other-rows-point-to).

```graphql
mutation {
  deleteHanaCustomer(where: { customer_id: { eq: 1 } }) {
    customer_id
    first_name
    last_name
  }
}
```

### Tracked function call

A function the project tracks, and the role may call, is a root field: `STABLE`/`IMMUTABLE`
functions on `Query`, `VOLATILE` ones on `Mutation`. It returns rows of its return table, filtered
and projected by the role's select permission on that table. Procedures are never exposed.

```graphql
mutation {
  hanaTransferBetweenWallets(p_from: 1, p_to: 2, p_amount: 200.00) {
    wallet_id
    balance
  }
}
```

See [Functions →](../features/functions.md) for full documentation.

---

## Several writes in one mutation

On a SQL database the write fields of one mutation run one after another, in the order sent, in one
transaction. A later field sees what earlier ones wrote, so two writes to one row are both saved. If one
fails, none is saved. On Postgres all of them together get the time one statement would.

Because each field is its own statement, a foreign key that is not deferred is checked after each one:
create a parent before its children, and delete children before their parent.

`update…Collection` and `deleteFrom…Collection` lock the rows they pick (up to `atMost`). A row another
request is changing is waited for, and written only if it still matches the filter. On a Postgres view, and
for a delete on a table the database login may not update or one under the database's own row security,
rows are not locked and such a row can be left out.

---

## Filtering

Every query accepts a `where` argument with per-column filter inputs.

### Available Operators

| Operator | Types | Example |
|----------|-------|---------|
| `eq` | All | `{ status: { eq: "active" } }` |
| `neq` | All | `{ status: { neq: "cancelled" } }` |
| `gt` / `gte` | Numeric, Date | `{ total_amount: { gte: 100 } }` |
| `lt` / `lte` | Numeric, Date | `{ price: { lte: 50 } }` |
| `in` | All | `{ status: { in: ["pending", "shipped"] } }` |
| `notIn` | All | `{ status: { notIn: ["cancelled"] } }` |
| `isNull` | All | `{ email: { isNull: true } }` |
| `isNotNull` | All | `{ email: { isNotNull: true } }` |
| `contains` | String | `{ last_name: { contains: "smith" } }` |
| `startsWith` | String | `{ email: { startsWith: "alice" } }` |
| `endsWith` | String | `{ email: { endsWith: "@example.com" } }` |
| `like` | String | `{ email: { like: "%@gmail%" } }` |
| `ilike` | String (PG) | `{ name: { ilike: "%alice%" } }` |

### JSON Operators (PostgreSQL)

| Operator | Description |
|----------|-------------|
| `hasKey` | JSON object contains this key |
| `hasKeys` | JSON object contains all these keys |
| `contains` | JSON is a superset of this value |
| `containedBy` | JSON is a subset of this value |

```graphql
{
  hanaEnhancedTypes(where: {
    jsonb_col: {
      hasKey: "score"
      contains: "{\"active\": true}"
    }
  }) {
    id
    name
    jsonb_col
  }
}
```

### Array Operators (PostgreSQL)

| Operator | Description |
|----------|-------------|
| `contains` | Array contains this element |
| `overlaps` | Array overlaps with these values |
| `arrayHasAny` | Array contains any of these values |
| `arrayHasAll` | Array contains all these values |

```graphql
{
  hanaEnhancedTypes(where: {
    text_array: { arrayHasAny: ["postgresql", "graphql"] }
  }) {
    id
    name
    text_array
  }
}
```

### OR Conditions

```graphql
{
  hanaCustomer(where: { or: [
    { first_name: { eq: "MARY" } }
    { first_name: { eq: "JOHN" } }
  ] }) {
    customer_id
    first_name
    last_name
  }
}
```

---

## Relationships

### Forward (Many-to-One)

A FK column adds an object relationship named after the column without its `_id`
(`customer_id` → `hanaCustomer`, `home_team_id` → `publicHomeTeam`):

```graphql
{
  hanaOrders {
    order_id
    hanaCustomer {
      first_name
      last_name
    }
  }
}
```

The older name built from the whole column (`hanaCustomerId`) still answers and is marked deprecated in
introspection. A name that would clash with a column or another relationship is not added.

### Reverse (One-to-Many)

The referenced table gets a list field for the rows that point to it. It takes the same `where`,
`orderBy`, `limit` and `offset` as a table's list (the role's own row limit still applies):

```graphql
{
  hanaCustomer {
    customer_id
    first_name
    hanaOrders(where: { status: { eq: "paid" } }, orderBy: { order_date: DESC }, limit: 5) {
      order_id
      total_amount
    }
  }
}
```

When a table points at another through several FKs (`matches.home_team_id`, `matches.away_team_id`),
each list is named by its key: `publicMatchesByHomeTeam`, `publicMatchesByAwayTeam`. The older names
(`publicMatchesHomeTeamId`, ...) still answer and are deprecated.

### Aliases

Aliases work at every depth, inside relationships, connections, aggregates and mutation results:
`{ publicMatches { matchId: id home: publicHomeTeam { teamName: name } } }`.

### bigint and decimal

bigint and numeric/decimal columns are read as strings holding every digit (`"9223372036854775807"`,
`"19.90"`), in GraphQL and REST, on Postgres and MySQL. A JSON number past 2^53, or with more than
about 15 significant digits, is rounded by JavaScript's parser. Filters and writes take either a
string or a number. Sums and averages over these columns are strings too.

### Composite Foreign Keys (PostgreSQL)

Multi-column FKs work the same way — include all FK columns:

```graphql
{
  hanaChildTable {
    child_id
    parent_id1
    parent_id2
    description
    hanaParentTable {
      name
    }
  }
}
```

---

## Computed Fields (PostgreSQL)

Functions of one table row (`customer_full_name(c customer)`) are reflected but **not exposed**
for GA, to any role, `service` included: they are functions the project does not track, and an
untracked function is unreachable. Selecting one answers `Unknown field(s): <name>`. Use a view,
or a [tracked function](../features/functions.md) that returns rows of a table. A later step may
let a function be tracked as a computed field.

---

## Views (Read-Only)

Views and materialized views appear as read-only query fields (no mutations generated):

```graphql
# PostgreSQL views from initdb.sql
{ hanaActiveCustomers { customer_id first_name last_name email } }
{ hanaPostsWithAuthors { id title author_username published } }
{ hanaEnhancedTypesSummary { id name json_name array_size } }

# MySQL views
{ hanaActiveCustomers { customer_id first_name last_name email } }
{ hanaOrdersSummary { customer_id first_name order_count total_spent } }
{ hanaHighValueOrders { order_id total status first_name last_name } }
```

---

## Composite Primary Keys (PostgreSQL)

Tables with composite PKs work with all CRUD operations. Name every PK column in the `where` to reach one row:

```graphql
# Create
mutation {
  createHanaOrderItems(input: { order_id: 1, product_id: 2, quantity: 3, price: 59.99 }) {
    order_id product_id quantity price
  }
}

# Update — all PK columns in the where
mutation {
  updateHanaOrderItems(where: { order_id: { eq: 1 }, product_id: { eq: 2 } }, input: { quantity: 5 }) {
    order_id product_id quantity
  }
}

# Delete — all PK columns in the where
mutation {
  deleteHanaOrderItems(where: { order_id: { eq: 1 }, product_id: { eq: 2 } }) {
    order_id product_id
  }
}
```

---

## Row-Level Security

Send a JWT in the `Authorization` header. Excalibase verifies the token and evaluates the caller's role permissions inside the engine; no PostgreSQL session variable is set for you.

```http
POST /{projectId}/graphql HTTP/1.1
Authorization: Bearer eyJhbGciOiJFUzI1NiJ9...
Content-Type: application/json
```

A permission filter refers to the caller with the `X-Excalibase-User-Id` session variable, which is filled from the token's `sub` (or the claim path the project's JWT settings name), never from a custom claim:

```yaml
tables:
  - table: public.rls_orders
    role: user
    select:
      filter: {"user_id": {"_eq": "X-Excalibase-User-Id"}}
      columns: "*"
```

Each user sees only their own rows, with no application-level filtering needed. Requires `jwt-enabled: true` and a configured `auth.jwks-url` or public key.

A mutation whose written rows fail the role's permission `check` (inserting a row the caller could not own, or reassigning a row out of their permission) rolls back whole and fails with a typed error instead of database text:

```json
{
  "errors": [
    {
      "message": "A written row does not pass the role's permission check",
      "extensions": { "code": "permission_check_failed" }
    }
  ]
}
```

Match on `extensions.code`: `permission_check_failed` for a failed check, `missing_session_variable` / `invalid_session_variable` when a permission needs a session variable the request lacks or cannot convert. Reads never raise — filtered rows are simply absent.

See [API permissions →](../features/permissions.md) for the model and the [error contract](../features/rls-architecture.md#error-contract).

---

## Real-Time Subscriptions (PostgreSQL)

Excalibase uses PostgreSQL logical replication (CDC) to push live changes over WebSocket:

```graphql
subscription {
  hanaCustomerChanges {
    operation
    data { customer_id first_name last_name }
  }
}
```

See [Subscriptions →](../features/subscriptions.md) for setup and configuration.

---

## Type Mappings

`BIGINT` and `NUMERIC`/`DECIMAL` are strings in GraphQL and REST alike: a 64-bit integer or
an exact decimal does not fit a JavaScript number. Inputs take a string or a number.

### PostgreSQL

| DB Type | GraphQL Type |
|---------|-------------|
| `INTEGER`, `SMALLINT` | `Int` |
| `BIGINT` | `BigInteger`, sent as a string (`"9007199254740993"`) |
| `NUMERIC`, `DECIMAL` | `BigDecimal`, sent as a string (`"19.90"`) |
| `REAL`, `DOUBLE PRECISION` | `Float` |
| `TEXT`, `VARCHAR`, `CHAR` | `String` |
| `BOOLEAN` | `Boolean` |
| `DATE`, `TIMESTAMP`, `TIMESTAMPTZ` | `String` |
| `TIMETZ`, `INTERVAL` | `String` |
| `JSON`, `JSONB` | `JSON` (custom scalar) |
| `INTEGER[]`, `TEXT[]`, etc. | `[Int]`, `[String]`, etc. |
| `INET`, `CIDR`, `MACADDR` | `String` |
| `BYTEA` | `String` (hex-encoded) |
| `XML` | `String` |
| `BIT(n)`, `VARBIT(n)` | `String` |
| `UUID` | `ID` |
| Custom `ENUM` | GraphQL enum type |
| Custom composite type | GraphQL object type |
| Domain type | Mapped to base type |

### MySQL

| DB Type | GraphQL Type |
|---------|-------------|
| `INT`, `SMALLINT`, `TINYINT` | `Int` |
| `BIGINT` | `BigInteger`, sent as a string |
| `DECIMAL` | `BigDecimal`, sent as a string |
| `FLOAT`, `DOUBLE` | `Float` |
| `VARCHAR`, `TEXT`, `CHAR` | `String` |
| `TINYINT(1)` | `Boolean` |
| `DATE`, `DATETIME`, `TIMESTAMP` | `String` |
| `JSON` | `String` (JSON-serialized) |
| `ENUM(...)` | GraphQL enum type |

---

## Security

All queries use parameterized statements — SQL injection is not possible through the GraphQL interface. Input is validated against the generated type schema before execution.

Query depth is limited to prevent overly complex nested queries from reaching the database.
