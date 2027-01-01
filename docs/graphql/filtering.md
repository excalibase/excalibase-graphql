# GraphQL Filtering Documentation

Excalibase GraphQL uses an object-based filtering syntax that is consistent with industry standards and PostgREST-style APIs, with support for Enhanced PostgreSQL Types.

!!! info "Which operators work on my database?"
    The schema generated for your server only includes operators your DB supports. See the **[database compatibility matrix](../database-compatibility.md)** for the canonical list (PostgreSQL vs MySQL, operator-by-operator, with side-by-side SQL).

## Filter Syntax Overview

### The `where` argument

Filters are nested objects under `where`, one object per column, with the operator inside:

```graphql
{
  hanaCustomer(where: { customer_id: { eq: 5 } }) {
    customer_id
    first_name
    last_name
  }
}
```

The older flat form (`hanaCustomer(customer_id: 5)`, `customer_id_gte: 5`) and an `or` argument next to `where`
are not accepted: the request is refused with `Unknown argument`. Put `or` and `and` inside `where`.

## 🎯 Enhanced PostgreSQL Types Filtering ✅ **NEW**

We now support comprehensive filtering for enhanced PostgreSQL types including JSON/JSONB, arrays, enhanced datetime, network types, and more.

The examples in this page run against the sample `hana` schema of the [quick start](../quick-start.md). A snippet that
starts with `where:` goes inside the `where` argument of the table named in its `# on` comment; the sample table
`enhanced_types` (`hanaEnhancedTypes`) has a column of each type below.

### JSON/JSONB Filtering ✅ **NEW**

The key and containment operators run on JSONB columns (`jsonb_col`). PostgreSQL has no equality or key operators for the plain `json` type, so a `json` column (`json_col`) can only be checked with `isNull` and `isNotNull`.

**Basic JSON Operations:**
```graphql
# on hanaEnhancedTypes
# JSON equality (the whole document)
where: { jsonb_col: { eq: "{\"tags\": [\"developer\", \"java\"], \"score\": 95, \"active\": true}" } }

# JSON not equals
where: { jsonb_col: { neq: "{\"active\": false}" } }

# Check if JSON has a key
where: { jsonb_col: { hasKey: "preferences" } }

# Check if JSON has all of these keys
where: { jsonb_col: { hasKeys: ["user_id", "preferences"] } }

# Check if JSON has any of these keys
where: { jsonb_col: { hasAnyKeys: ["theme", "preferences"] } }

# JSON contains (supports nested objects)
where: { jsonb_col: { contains: "{\"preferences\": {\"theme\": \"dark\"}}" } }

# A plain json column can only be checked for null
where: { json_col: { isNotNull: true } }

# JSON path checks are REST only (`jsonpath`, see the REST filtering page)
```

**Complex JSON Filtering:**
```graphql
{
  hanaEnhancedTypes(where: {
    jsonb_col: {
      hasKey: "preferences",
      contains: "{\"user_id\": 123}"
    }
  }) {
    name
    jsonb_col
  }
}
```

### Array Type Filtering ✅ **NEW**

Array operators take a list, even for one element: `contains: ["postgresql"]`. A single string such as
`contains: "postgresql"` is refused with `invalid_value` (`malformed array literal`).

**Array Operations:**
```graphql
# on hanaEnhancedTypes
# Array contains these elements
where: { text_array: { contains: ["postgresql"] } }

# Array has any of these elements
where: { text_array: { arrayHasAny: ["graphql", "java"] } }

# Array has all of these elements
where: { text_array: { arrayHasAll: ["postgresql", "java"] } }

# Array shares an element with the list
where: { int_array: { overlaps: [10, 99] } }

# Check if array is not null
where: { text_array: { isNotNull: true } }
```

**Real-world Array Examples:**
```graphql
{
  hanaEnhancedTypes(where: {
    text_array: { contains: ["postgresql"] },
    int_array: { arrayHasAny: [10, 99] }
  }) {
    name
    text_array
    int_array
  }
}
```

### Enhanced DateTime Filtering ✅ **NEW**

**Timezone-Aware Operations:**
```graphql
# on hanaEnhancedTypes
# TIMESTAMPTZ filtering with timezone
where: { timestamptz_col: { gte: "2023-01-01T00:00:00Z" } }

# Time zone comparison
where: { timestamptz_col: {
  gte: "2023-02-01T00:00:00+05:00",
  lt: "2023-03-01T00:00:00+05:00"
} }

# INTERVAL operations
where: { interval_col: { gt: "2 hours" } }

# TIMETZ filtering
where: { timetz_col: { gte: "09:00:00+00", lt: "17:00:00+00" } }
```

**DateTime Range Queries:**
```graphql
{
  hanaEnhancedTypes(where: {
    timestamptz_col: {
      gte: "2023-01-01T00:00:00Z",
      lt: "2023-03-01T00:00:00Z"
    },
    name: { startsWith: "Test" }
  }) {
    name
    timestamptz_col
  }
}
```

### Network Type Filtering ✅ **NEW**

INET, CIDR and MACADDR columns take `eq`, `neq`, `in`, `notIn`, `isNull` and `isNotNull`.

**Network Address Operations:**
```graphql
# on hanaEnhancedTypes
# INET filtering
where: { inet_col: { eq: "192.168.1.1" } }

# CIDR filtering
where: { cidr_col: { eq: "192.168.0.0/24" } }

# MACADDR filtering
where: { macaddr_col: { eq: "08:00:27:00:00:00" } }

# One of several addresses
where: { inet_col: { in: ["192.168.1.1", "10.0.0.1"] } }
```

**Network Type Examples:**
```graphql
{
  hanaEnhancedTypes(where: {
    inet_col: { in: ["192.168.1.1", "10.0.0.1"] },
    name: { startsWith: "Test" }
  }) {
    name
    inet_col
    macaddr_col
  }
}
```

### Binary and XML Type Filtering ✅ **NEW**

**Binary Data (BYTEA):**
```graphql
# on hanaEnhancedTypes
# Binary data existence
where: { bytea_col: { isNotNull: true } }

# Binary data equality (a hex string with the \x prefix)
where: { bytea_col: { eq: "\\x48656c6c6f" } }
```

**XML Operations:**
```graphql
# on hanaEnhancedTypes
# An XML column can be checked for null only
where: { xml_col: { isNotNull: true } }
```

### Precision Numeric Filtering ✅ **NEW**

**NUMERIC Types:**
```graphql
# on hanaEnhancedTypes
# Precision numeric operations
where: { numeric_col: { gte: 1000.00, lte: 3000.00 } }

where: { numeric_col: { gt: 2000.00 } }

# Decimal precision handling
where: { numeric_col: { eq: 1234.56 } }
```

## Available Filter Operations

What each database runs is on the [compatibility matrix](../database-compatibility.md); an operator the database
cannot run is not in its schema and is refused with an error.

### All Data Types
- `eq`, `neq`, `isNull`, `isNotNull`
- `in`, `notIn` on every type except boolean, JSON and array columns

### String Operations
- `contains`, `startsWith`, `endsWith`, `like`, `ilike`
- `regex` — POSIX regex, case-sensitive (Postgres `~`)
- `iregex` — POSIX regex, case-insensitive (Postgres `~*`)

### Numeric Operations
- `gt`, `gte`, `lt`, `lte`

### JSON Operations ✅ **NEW**
- `hasKey`, `hasKeys`, `hasAnyKeys`, `contains`, `containedBy` (JSONB columns)

### Array Operations ✅ **NEW**
- `contains`, `containedBy`, `overlaps`, `arrayContains`, `arrayHasAny`, `arrayHasAll` (each takes a list)

### Network Operations ✅ **NEW**
- `eq`, `neq`, `in`, `notIn` (INET, CIDR and MACADDR columns)

### Date/Time Operations
- Supports multiple formats: `"2023-12-25"`, `"2023-12-25T14:30:00Z"`, ISO 8601 with timezones

### Full-Text Search on tsvector columns ✅ **NEW**
- `search` — plain user text via `plainto_tsquery`
- `webSearch` — Google-style `"phrase"` / `OR` / `-exclusion` via `websearch_to_tsquery`
- `phraseSearch` — adjacency-required phrase match via `phraseto_tsquery`
- `rawSearch` — raw tsquery syntax (`foo & bar | baz`) via `to_tsquery` — throws on bad input

See the [Full-Text & Vector Search guide](../features/search-and-vector.md) for
how to set up a `tsvector` column, pick between the variants, and use the
equivalent REST operators (`plfts`, `phfts`, `wfts`, `fts`).

### Enum Column Filters ✅ **NEW**

Columns backed by a Postgres `ENUM` type get a **per-enum filter input**
(e.g. `KanbanIssueStatusFilterInput` for the `status` column of `kanban.issues`, type
`issue_status`). Supported operators:

- `eq`, `neq` — typed to the enum
- `in`, `notIn` — list of enum values
- `isNull`, `isNotNull`

Write values as **bare GraphQL enum literals**; a member name that is not in the enum is refused with `invalid_value`:

```graphql
{ kanbanIssues(where: { status: { eq: todo } }) { id title } }
{ kanbanIssues(where: { status: { in: [todo, done] } }) { id title } }
```

The enum member set is discoverable via standard GraphQL introspection —
query `__type(name: "KanbanIssueStatus") { enumValues { name } }` to get the
exact case-sensitive names. Code generators (graphql-codegen, etc.) pick
these up automatically.

### Vector k-NN on pgvector columns ✅ **NEW**
- Top-level `vector` argument (not inside `where`) — k-NN ordering takes
  precedence over `orderBy` and `limit`.
- Supports `L2`, `COSINE`, `IP` distance metrics
- See the [Full-Text & Vector Search guide](../features/search-and-vector.md) for
  the full input shape and REST-side `vector.{json}` syntax.

## Equality Operations

```graphql
# on hanaCustomer
# Equals
where: { customer_id: { eq: 5 } }

# Not equals
where: { customer_id: { neq: 5 } }
```

## Comparison Operations

```graphql
# on hanaCustomer
# Greater than
where: { customer_id: { gt: 10 } }

# Greater than or equal
where: { customer_id: { gte: 10 } }

# Less than
where: { customer_id: { lt: 3 } }

# Less than or equal
where: { customer_id: { lte: 3 } }

# Range query (multiple conditions on same field)
where: { customer_id: { gte: 5, lte: 7 } }
```

## String Operations

```graphql
# on hanaCustomer
# Contains text
where: { first_name: { contains: "AR" } }

# Starts with text
where: { first_name: { startsWith: "MA" } }

# Ends with text
where: { last_name: { endsWith: "SON" } }

# SQL LIKE pattern
where: { first_name: { like: "J%" } }

# Case-insensitive LIKE pattern
where: { first_name: { ilike: "john" } }

# on hanaPosts
# POSIX regex, case-sensitive (Postgres ~)
where: { title: { regex: "^Spring" } }

# POSIX regex, case-insensitive (Postgres ~*)
where: { title: { iregex: "(graphql|docker)" } }
```

!!! note "Regex vs like/ilike"
    `like`/`ilike` use SQL pattern syntax (`%` / `_`) and can use a btree
    index. `regex`/`iregex` use POSIX regex and **cannot** use an ordinary
    btree index — for heavy use create a GIN trigram index via
    `CREATE EXTENSION pg_trgm; CREATE INDEX ... USING GIN (col gin_trgm_ops);`.

## Null Operations

```graphql
# on hanaCustomer
# Is null
where: { email: { isNull: true } }

# Is not null
where: { email: { isNotNull: true } }
```

## List Operations

```graphql
# on hanaCustomer
# In list of values
where: { customer_id: { in: [5, 6, 7] } }

# Not in list of values
where: { customer_id: { notIn: [1, 2, 3] } }
```

## OR Conditions

### Simple OR

```graphql
{
  hanaCustomer(where: { or: [
    { customer_id: { eq: 5 } },
    { customer_id: { eq: 6 } }
  ] }) {
    customer_id
    first_name
    last_name
  }
}
```

### Complex OR with Different Fields

```graphql
{
  hanaCustomer(where: { or: [
    { customer_id: { lt: 5 } },
    { customer_id: { gt: 10 } }
  ] }) {
    customer_id
    first_name
    last_name
  }
}
```

### OR with Enhanced Types ✅ **NEW**

```graphql
{
  hanaEnhancedTypes(where: { or: [
    { jsonb_col: { hasKey: "preferences" } },
    { text_array: { contains: ["java"] } },
    { inet_col: { eq: "192.168.1.1" } }
  ] }) {
    id
    name
    jsonb_col
    text_array
    inet_col
  }
}
```

### OR with Multiple Conditions

```graphql
{
  hanaCustomer(where: { or: [
    { first_name: { eq: "JOHN" }, active: { eq: true } },
    { customer_id: { gte: 10 } }
  ] }) {
    customer_id
    first_name
    last_name
    active
  }
}
```

## Combining WHERE and OR

`or` goes inside `where`, next to the column filters. Everything in the same `where` is combined with AND logic:

```graphql
{
  hanaCustomer(
    where: {
      active: { eq: true }
      or: [
        { customer_id: { lt: 3 } },
        { customer_id: { gt: 10 } }
      ]
    }
  ) {
    customer_id
    first_name
    last_name
    active
  }
}
```

This translates to SQL: `WHERE active = true AND (customer_id < 3 OR customer_id > 10)`

### Enhanced Types with WHERE and OR ✅ **NEW**

```graphql
{
  hanaEnhancedTypes(
    where: {
      text_array: { arrayHasAny: ["postgresql", "apple"] }
      or: [
        { json_col: { isNotNull: true } },
        { id: { in: [1, 2, 3] } }
      ]
    }
  ) {
    name
    text_array
    json_col
  }
}
```

## Pagination with Filters

### Offset-Based Pagination

```graphql
{
  hanaCustomer(
    where: { active: { eq: true } }
    limit: 10
    offset: 2
    orderBy: { customer_id: ASC }
  ) {
    customer_id
    first_name
    last_name
  }
}
```

### Enhanced Types Pagination ✅ **NEW**

```graphql
{
  hanaEnhancedTypes(
    where: {
      text_array: { contains: ["java"] },
      timestamptz_col: { gte: "2023-01-01T00:00:00Z" }
    }
    limit: 10
    orderBy: { timestamptz_col: DESC }
  ) {
    name
    text_array
    timestamptz_col
    jsonb_col
  }
}
```

### Cursor-Based Pagination

```graphql
{
  hanaCustomerConnection(
    where: { customer_id: { gte: 5 } }
    first: 3
    orderBy: { customer_id: ASC }
  ) {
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

## Filter Types by Data Type

### String Filters
- `eq`, `neq`, `contains`, `startsWith`, `endsWith`, `like`, `ilike`, `regex`, `iregex`, `isNull`, `isNotNull`, `in`, `notIn`

### Enum Filters ✅ **NEW**
- `eq`, `neq`, `in`, `notIn`, `isNull`, `isNotNull` — values typed to the column's enum

### Integer/Numeric Filters
- `eq`, `neq`, `gt`, `gte`, `lt`, `lte`, `isNull`, `isNotNull`, `in`, `notIn`

### Boolean Filters
- `eq`, `neq`, `isNull`, `isNotNull`

### DateTime Filters
- `eq`, `neq`, `gt`, `gte`, `lt`, `lte`, `isNull`, `isNotNull`, `in`, `notIn`

### JSON Filters ✅ **NEW**
- `eq`, `neq`, `hasKey`, `hasKeys`, `hasAnyKeys`, `contains`, `containedBy`, `isNull`, `isNotNull` (JSONB; a plain `json` column takes `isNull` and `isNotNull`)

### Array Filters ✅ **NEW**
- `eq`, `neq`, `contains`, `containedBy`, `overlaps`, `arrayContains`, `arrayHasAny`, `arrayHasAll`, `isNull`, `isNotNull`

### Network Filters ✅ **NEW**
- `eq`, `neq`, `in`, `notIn`, `isNull`, `isNotNull`

**Supported Date Formats:**
- `"2023-12-25"` (yyyy-MM-dd)
- `"2023-12-25 14:30:00"` (yyyy-MM-dd HH:mm:ss)
- `"2023-12-25 14:30:00.123"` (with milliseconds)
- `"2023-12-25T14:30:00Z"` (ISO 8601)
- `"2023-12-25T14:30:00+05:00"` (ISO 8601 with timezone) ✅ **NEW**

## Examples by Use Case

### Find Records with Specific JSON Settings ✅ **NEW**

```graphql
{
  hanaEnhancedTypes(where: {
    jsonb_col: {
      hasKey: "preferences",
      contains: "{\"preferences\": {\"notifications\": false}}"
    }
  }) {
    name
    jsonb_col
  }
}
```

### Find Records with Specific Array Values ✅ **NEW**

```graphql
{
  hanaEnhancedTypes(where: {
    text_array: { arrayHasAny: ["postgresql", "graphql"] },
    name: { startsWith: "Test" }
  }) {
    name
    text_array
  }
}
```

### Find Hosts by Address ✅ **NEW**

```graphql
{
  hanaEnhancedTypes(where: {
    inet_col: { in: ["192.168.1.1", "10.0.0.1"] },
    timestamptz_col: { gte: "2023-01-01T00:00:00Z" }
  }) {
    name
    inet_col
    timestamptz_col
  }
}
```

### Find Customers by Email Domain

```graphql
{
  hanaCustomer(where: { email: { endsWith: "@example.com" } }) {
    customer_id
    first_name
    last_name
  }
}
```

### Find Recent Customers

```graphql
{
  hanaCustomer(where: { create_date: { gte: "2006-01-01" } }) {
    customer_id
    first_name
    last_name
    create_date
  }
}
```

### Search by Name Pattern

```graphql
{
  hanaCustomer(where: { first_name: { ilike: "mar%" } }) {
    customer_id
    first_name
    last_name
  }
}
```

### Complex Business Logic with Enhanced Types ✅ **NEW**

```graphql
{
  hanaEnhancedTypes(
    where: {
      numeric_col: { gt: 1000 },
      json_col: { isNotNull: true }
      or: [
        {
          text_array: { contains: ["apple"] },
          timestamptz_col: { gte: "2023-01-01T00:00:00Z" }
        },
        {
          jsonb_col: { hasKey: "user_id" },
          inet_col: { eq: "10.0.0.1" }
        }
      ]
    }
    orderBy: { created_at: DESC }
    limit: 20
  ) {
    id
    name
    jsonb_col
    text_array
    timestamptz_col
    inet_col
  }
}
```

### Complex Business Logic

```graphql
{
  hanaCustomer(
    where: {
      active: { eq: true }
      or: [
        { first_name: { startsWith: "M" }, customer_id: { lt: 5 } },
        { first_name: { startsWith: "J" }, customer_id: { gte: 5 } }
      ]
    }
    orderBy: { customer_id: DESC }
    limit: 20
  ) {
    customer_id
    first_name
    last_name
    active
  }
}
```

## Performance Tips

1. **Use Indexes**: Ensure database columns used in filters have appropriate indexes
   - **JSON/JSONB**: Use GIN indexes for JSON operations
   - **Arrays**: Use GIN indexes for array operations
   - **Network Types**: Use GIST indexes for network operations
2. **Limit Results**: Always use `limit` or pagination to avoid large result sets
3. **Specific Filters**: Use specific filters (like `eq`, `in`) when possible instead of pattern matching
4. **Order By**: Include `orderBy` for consistent pagination results
5. **Enhanced Types**: Use appropriate operators for each type (JSONB key and containment operators vs simple equality)

## Security Features

### SQL Injection Prevention

All filter operations are parameterized to prevent SQL injection:

```graphql
# This is safe - parameters are properly escaped
{
  hanaUsers(where: { username: { eq: "'; DROP TABLE users; --" } }) {
    id username
  }
}
```

### Enhanced Types Security ✅ **NEW**

```graphql
# Text that is not valid JSON is refused with invalid_value; nothing runs
{
  hanaEnhancedTypes(where: {
    jsonb_col: {
      contains: "'; DROP TABLE users; --"
    }
  }) {
    id name jsonb_col
  }
}

# Array injection attempts are parameterized
{
  hanaEnhancedTypes(where: {
    text_array: {
      arrayHasAny: ["'; DELETE FROM posts; --", "tech"]
    }
  }) {
    name text_array
  }
}
```

### Input Validation

- **Type validation** for all filter inputs
- **Length validation** for string inputs
- **Character encoding** validation
- **JSON structure** validation ✅ **NEW**
- **Array format** validation ✅ **NEW**
- **Network address** validation ✅ **NEW**

## Moving from the flat syntax

Flat arguments become a `where` object. Several operators on one column go in the same object:

```graphql
{
  hanaCustomer(where: {
    customer_id: { gte: 5, lte: 7 },
    active: { eq: true }
  }) {
    customer_id
    first_name
    last_name
  }
}
```

### Enhanced Types Migration ✅ **NEW**

**Before (Not Supported):**
```graphql
# JSON/Array filtering was not available
```

**After (Enhanced Support):**
```graphql
{
  hanaEnhancedTypes(where: {
    jsonb_col: { hasKey: "preferences" },
    text_array: { contains: ["java"] },
    inet_col: { eq: "10.0.0.1" }
  }) {
    name
    jsonb_col
    text_array
    inet_col
  }
}
```

### Migration Benefits

The new syntax with enhanced types provides:
- **Better IDE support** with GraphQL tooling
- **Type safety** with proper GraphQL types for enhanced PostgreSQL types
- **Consistent API** following GraphQL best practices
- **Enhanced readability** with nested object structure
- **Future extensibility** for more complex filter operations
- **JSON/JSONB support** with key checking and containment ✅ **NEW**
- **Array operations** with element and subset matching ✅ **NEW**
- **Network type filtering** with equality and list matching ✅ **NEW**

## Error Handling

### Invalid Filter Values

A filter value that the column's type cannot hold (a malformed date, a non-number for an integer column, a
malformed uuid) is refused with the code `invalid_value`. The error names the column when the engine can tell which one it was.

```graphql
# String value for an integer field
{
  hanaUsers(where: { id: { eq: "not-a-number" } }) {
    id username
  }
}
```

Response:
```json
{
  "errors": [
    {
      "message": "Invalid value for column 'id' of hana.users: \"not-a-number\" is not an integer",
      "extensions": {
        "code": "invalid_value",
        "column": "id"
      }
    }
  ]
}
```

A malformed date (`created_at: { eq: "invalid-date" }`) or a text that is not valid JSON answers `invalid_value` as well; the column is named in `extensions` when the engine can tell which one it was. Over REST
(`?id=eq.not-a-number`) the answer is HTTP `400` with `{"code": "invalid_value", "column": "id", ...}`.

## 🔑 Composite Key Filtering ✅ **NEW**

Excalibase GraphQL provides comprehensive filtering support for tables with composite primary keys and composite foreign keys, allowing you to filter by multiple key components simultaneously.

### Composite Primary Key Filtering

**Filter by specific composite key:**
```graphql
{
  hanaOrderItems(where: {
    order_id: { eq: 2 }
    product_id: { eq: 3 }
  }) {
    order_id
    product_id
    quantity
    price
  }
}
```

**Filter by single component of composite key:**
```graphql
{
  hanaOrderItems(where: {
    order_id: { eq: 1 }
  }) {
    order_id
    product_id
    quantity
    price
  }
}
```

**Filter with ranges on composite keys:**
```graphql
{
  hanaOrderItems(where: {
    order_id: { gte: 1, lte: 3 }
    product_id: { in: [1, 2, 3] }
  }) {
    order_id
    product_id
    quantity
    price
  }
}
```

### Composite Foreign Key Filtering

**Filter child table by composite foreign key:**
```graphql
{
  hanaChildTable(where: {
    parent_id1: { eq: 1 }
    parent_id2: { eq: 2 }
  }) {
    child_id
    parent_id1
    parent_id2
    description
    hanaParentTable {        # Automatic relationship resolution
      parent_id1
      parent_id2
      name
    }
  }
}
```

### Complex OR Operations with Composite Keys

**Multiple composite key combinations:**
```graphql
{
  hanaOrderItems(where: {
    or: [
      { order_id: { eq: 1 }, product_id: { eq: 1 } },
      { order_id: { eq: 1 }, product_id: { eq: 2 } },
      { order_id: { eq: 2 }, product_id: { eq: 3 } }
    ]
  }) {
    order_id
    product_id
    quantity
    price
  }
}
```

**Mixed individual and composite conditions:**
```graphql
{
  hanaOrderItems(where: {
    or: [
      { order_id: { eq: 1 } },                    # All items for order 1
      { product_id: { eq: 5 } },                  # All instances of product 5
      { order_id: { eq: 2 }, product_id: { eq: 3 } }  # Specific composite key
    ]
  }) {
    order_id
    product_id
    quantity
    price
  }
}
```

### Advanced Composite Key Filtering

**Combine with other field filters:**
```graphql
{
  hanaOrderItems(where: {
    order_id: { eq: 2 }
    product_id: { gte: 1 }
    quantity: { gt: 2 }
    price: { lt: 700.00 }
  }) {
    order_id
    product_id
    quantity
    price
  }
}
```

**Relationship fields next to a filter on the composite foreign key:**

`where` filters the table's own columns; to narrow by a parent row, filter on the foreign-key columns and read the
parent through its relationship field.
```graphql
{
  hanaChildTable(where: {
    parent_id1: { eq: 1 }
    parent_id2: { gte: 1 }
  }) {
    child_id
    parent_id1
    parent_id2
    description
    hanaParentTable {
      parent_id1
      parent_id2
      name
    }
  }
}
```

### Composite Key Mutations with Filtering

**Update specific composite key record:**
```graphql
mutation {
  updateHanaOrderItems(
    where: {
      order_id: { eq: 2 }    # part of composite PK
      product_id: { eq: 3 }  # part of composite PK
    }
    input: {
      quantity: 10         # Updated field
      price: 299.99        # Updated field
    }
  ) {
    order_id
    product_id
    quantity
    price
  }
}
```

**Delete using composite key:**
```graphql
mutation {
  deleteHanaOrderItems(where: {
    order_id: { eq: 2 }
    product_id: { eq: 3 }
  }) {
    order_id
    product_id
    quantity
    price
  }
}
```

### Pagination with Composite Keys

**Ordered by composite primary key:**
```graphql
{
  hanaOrderItems(
    orderBy: { order_id: ASC, product_id: ASC }
    limit: 10
    offset: 1
  ) {
    order_id
    product_id
    quantity
    price
  }
}
```

**Cursor-based pagination with composite keys:**

Send the `pageInfo.endCursor` of one page as `after` on the next request (add `after: "<endCursor>"` to the
arguments below); a value that is not a cursor of this connection and order is refused.
```graphql
{
  hanaOrderItemsConnection(
    first: 10
    orderBy: { order_id: ASC }
  ) {
    edges {
      node {
        order_id
        product_id
        quantity
        price
      }
      cursor
    }
    pageInfo {
      hasNextPage
      hasPreviousPage
      startCursor
      endCursor
    }
  }
}
```

### Performance Considerations

For optimal performance with composite key filtering:

1. **Index Strategy**: Ensure composite indexes exist for your composite keys:
   ```sql
   CREATE INDEX idx_order_items_composite ON order_items (order_id, product_id);
   ```

2. **Query Optimization**: Filter by leading columns of composite indexes when possible:
   ```graphql
   # on hanaOrderItems
   # Optimal - uses composite index
   where: { order_id: { eq: 1 }, product_id: { eq: 2 } }

   # Less optimal - may not use full index
   where: { product_id: { eq: 2 } }
   ```

3. **Relationship Performance**: When filtering through relationships, include foreign key fields in your selection:
   ```graphql
   {
     hanaChildTable {
       child_id
       parent_id1     # Include FK fields for performance
       parent_id2     # Include FK fields for performance
       hanaParentTable {
         name
       }
     }
   }
   ```

## Testing and Quality Assurance

The filter operators are tested against real PostgreSQL, MySQL, SQLite and MongoDB databases, including refused
values and injection attempts.

For detailed testing documentation, see [Testing Documentation](../testing.md).

## Enhanced Types Support Summary ✅ **NEW**

| PostgreSQL Type | GraphQL Mapping | Filter Operations | Status |
|-----------------|-----------------|-------------------|---------|
| **JSON** | Custom `JSON` scalar | `isNull`, `isNotNull` | Null checks only |
| **JSONB** | Custom `JSON` scalar | `eq`, `neq`, `hasKey`, `hasKeys`, `hasAnyKeys`, `contains`, `containedBy`, `isNull`, `isNotNull` | ✅ Complete |
| **INTEGER[]** | `[Int]` list | `eq`, `neq`, `contains`, `containedBy`, `overlaps`, `arrayContains`, `arrayHasAny`, `arrayHasAll` | ✅ Complete |
| **TEXT[]** | `[String]` list | `eq`, `neq`, `contains`, `containedBy`, `overlaps`, `arrayContains`, `arrayHasAny`, `arrayHasAll` | ✅ Complete |
| **TIMESTAMPTZ** | `String` | `eq`, `neq`, `gt`, `gte`, `lt`, `lte` | ✅ Complete |
| **TIMETZ** | `String` | `eq`, `neq`, `gt`, `gte`, `lt`, `lte`, `in`, `notIn`, `isNull`, `isNotNull` | ✅ Complete |
| **INTERVAL** | `String` | `eq`, `neq`, `gt`, `gte`, `lt`, `lte` | ✅ Complete |
| **INET** | `String` | `eq`, `neq`, `in`, `notIn`, `isNull`, `isNotNull` | ✅ Complete |
| **CIDR** | `String` | `eq`, `neq`, `in`, `notIn`, `isNull`, `isNotNull` | ✅ Complete |
| **MACADDR** | `String` | `eq`, `neq`, `in`, `notIn`, `isNull`, `isNotNull` | ✅ Complete |
| **BYTEA** | `String` | `eq`, `neq` (hex with the `\x` prefix), `isNull`, `isNotNull` | ✅ Complete |
| **XML** | `String` | `isNull`, `isNotNull` | Null checks only |
| **NUMERIC(p,s)** | `BigDecimal` (string or number) | `eq`, `neq`, `gt`, `gte`, `lt`, `lte` | ✅ Complete |
| **Composite Keys** | Multiple types | All operations + OR/AND logic | ✅ Complete |


---

The new filtering syntax with enhanced PostgreSQL types support and comprehensive composite key functionality is more expressive, follows GraphQL best practices, and provides better tooling support in GraphQL IDEs while enabling powerful operations on JSON, arrays, network types, composite keys, and more advanced PostgreSQL data structures. 