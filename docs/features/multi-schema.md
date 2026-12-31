# Multi-Schema Support

Excalibase GraphQL can expose tables from multiple database schemas in a single GraphQL API. All types are prefixed with their schema name to avoid naming conflicts and ensure consistency.

## Configuration

`app.schemas` / `APP_SCHEMAS` (and the Helm value `app.allowedSchema`) do not limit what is served at the moment;
the permissions of the role do. The engine reads every user schema of the database and builds one GraphQL
API from them. What a role can reach inside it is decided by the [permissions](permissions.md), which name tables as
`<schema>.<table>`: a table with no permission for a role is not in that role's schema, so a schema none of whose
tables a role holds a permission for is not served to it. A `service` role, and an engine with authentication off,
are served every schema the database login can read.

### Schema Discovery

Excalibase reads the system catalogs and leaves out the system schemas (`pg_*` and `information_schema`) and the
tables and views that extensions own. The platform schemas `auth`, `excalibase` and `excalibase_meta` are never
served; add more names to that list with `APP_RESERVED_SCHEMAS` (comma separated).

## Naming Convention

Every table-derived GraphQL type is prefixed with its schema name:

| Schema | Table | Query Field | Type Name |
|--------|-------|-------------|-----------|
| `public` | `users` | `publicUsers` | `PublicUsers` |
| `sales` | `orders` | `salesOrders` | `SalesOrders` |
| `hana` | `customer` | `hanaCustomer` | `HanaCustomer` |

### Full naming pattern

| GraphQL element | Pattern | Example (`hana.customer`) |
|----------------|---------|---------------------------|
| List query | `{schema}{Table}` | `hanaCustomer` |
| Connection | `{schema}{Table}Connection` | `hanaCustomerConnection` |
| Aggregate | `{schema}{Table}Aggregate` | `hanaCustomerAggregate` |
| Create mutation | `create{Schema}{Table}` | `createHanaCustomer` |
| Update mutation | `update{Schema}{Table}` | `updateHanaCustomer` |
| Delete mutation | `delete{Schema}{Table}` | `deleteHanaCustomer` |
| Bulk create | `createMany{Schema}{Table}` | `createManyHanaCustomer` |
| Tracked function | `{schema}{Function}` | `hanaTransferBetweenWallets` |
| Subscription | `{schema}{Table}Changes` | `hanaCustomerChanges` |
| FK relationship | `{schema}{ReferencedTable}` | `hanaCustomer` (on orders) |
| Enum type | `{Schema}{EnumName}` | `HanaOrderStatus` |

The prefix is always applied, even with a single schema. This prevents client code from breaking when additional schemas are added later.

## Query Examples

### List with filter

```graphql
{
  hanaCustomer(
    where: { active: { eq: true } }
    orderBy: { last_name: ASC }
    limit: 10
  ) {
    customer_id
    first_name
    last_name
  }
}
```

### Cross-Schema Relationships

Foreign keys across schemas are resolved automatically. If `sales.orders` has a FK to `public.users`:

```graphql
{
  salesOrders {
    order_id
    amount
    publicUsers {
      user_id
      name
    }
  }
}
```

### Mutations

```graphql
mutation {
  createHanaCustomer(input: {
    first_name: "Alice"
    last_name: "Smith"
    email: "alice@example.com"
  }) {
    customer_id
  }
}
```

### Connection (Cursor Pagination)

```graphql
{
  hanaCustomerConnection(first: 10, after: "cursor_value") {
    edges {
      node { customer_id first_name }
      cursor
    }
    pageInfo { hasNextPage endCursor }
    totalCount
  }
}
```

### Aggregate

```graphql
{
  hanaOrdersAggregate {
    count
    sum { total_amount }
    avg { total_amount }
  }
}
```

## Introspection

Schema introspection returns prefixed type names:

```graphql
{
  __schema {
    queryType {
      fields { name }
    }
  }
}
```

Returns fields like `hanaCustomer`, `hanaCustomerConnection`, `hanaCustomerAggregate`, `salesOrders`, etc.

Enum types include a description showing their origin:

```graphql
{
  __type(name: "HanaOrderStatus") {
    kind
    description   # "Enum order_status from schema hana"
    enumValues { name }
  }
}
```

## Performance

Excalibase loads all schema metadata in a **single SQL query** regardless of how many schemas are configured. This uses a CTE (Common Table Expression) with `UNION ALL` that fetches columns, primary keys, foreign keys, views, enums, composite types, functions and procedures, and computed-field functions in one round-trip (reflected; see [Functions](functions.md) for what is exposed).

| Schemas | Queries |
|---------|---------|
| 1 | 1 |
| 5 | 1 |
| 10 | 1 |

## Docker Compose

```yaml
environment:
  APP_DATABASE_TYPE: postgres
  APP_RESERVED_SCHEMAS: internal,staging   # optional: schemas never served, in addition to the built-in ones
```

## MySQL

MySQL treats database names as schemas: the schema of a MySQL project is the database named in the JDBC URL.

```yaml
app:
  database-type: mysql
```

```graphql
{
  hanaCustomer {
    customer_id
    first_name
  }
}
```
