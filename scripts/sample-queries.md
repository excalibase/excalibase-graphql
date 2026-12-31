# Sample GraphQL Queries for E2E Testing

This file contains sample GraphQL queries that demonstrate the capabilities of Excalibase GraphQL with enhanced PostgreSQL types. These queries work with the data created by `initdb.sql`. Every field is prefixed with its schema (`hana`), and a relationship is named like the table it leads to (`hanaCustomer` on an order, `hanaOrders` on a customer).

## Basic Queries

### Get All Customers
```graphql
{
  hanaCustomer {
    customer_id
    first_name
    last_name
    email
    active
  }
}
```

### Customer with Filtering
```graphql
{
  hanaCustomer(where: { first_name: { eq: "MARY" } }) {
    customer_id
    first_name
    last_name
    email
  }
}
```

### OR Operations
```graphql
{
  hanaCustomer(where: { or: [
    { first_name: { eq: "MARY" } }, 
    { first_name: { eq: "JOHN" } }
  ] }) {
    customer_id
    first_name
    last_name
  }
}
```

## Enhanced PostgreSQL Types

### JSON/JSONB Queries
```graphql
{
  hanaEnhancedTypes {
    id
    name
    json_col
    jsonb_col
  }
}
```

### Array Types
```graphql
{
  hanaEnhancedTypes {
    id
    name
    int_array
    text_array
  }
}
```

### Network Types
```graphql
{
  hanaEnhancedTypes {
    id
    name
    inet_col
    cidr_col
    macaddr_col
  }
}
```

### DateTime Types
```graphql
{
  hanaEnhancedTypes {
    id
    name
    timestamptz_col
    timetz_col
    interval_col
  }
}
```

### All Enhanced Types
```graphql
{
  hanaEnhancedTypes {
    id
    name
    json_col
    jsonb_col
    int_array
    text_array
    timestamptz_col
    timetz_col
    interval_col
    numeric_col
    bytea_col
    inet_col
    cidr_col
    macaddr_col
    xml_col
    created_at
  }
}
```

## Relationships

### Orders with Customer Information
```graphql
{
  hanaOrders {
    order_id
    order_date
    total_amount
    status
    hanaCustomer {
      customer_id
      first_name
      last_name
      email
    }
  }
}
```

### Customer with Their Orders
```graphql
{
  hanaCustomer(where: { customer_id: { eq: 1 } }) {
    customer_id
    first_name
    last_name
    hanaOrders {
      order_id
      order_date
      total_amount
      status
    }
  }
}
```

## Deep Relationship Queries (5-6 Levels)

These use the large dataset of `benchmark-initdb.sql` (`make benchmark-dev`), not the sample stack.

### 6-Level Deep Query: Audit Trail to Time Entries
```graphql
{
  hanaAuditLogs(where: { action: { eq: "UPDATE" } }, limit: 20) {
    id
    action
    table_name
    changed_by
    hanaEmployees {
      first_name
      last_name
      department_id
      hanaDepartments {
        name
        company_id
        hanaCompanies {
          name
          industry
          hanaProjects {
            name
            status
            hanaTimeEntries {
              hours_worked
              entry_date
            }
          }
        }
      }
    }
  }
}
```

### 6-Level Deep Query: Time Entries to Project Assignments
```graphql
{
  hanaTimeEntries(where: { hours_worked: { gte: 8 } }, limit: 25) {
    id
    hours_worked
    entry_date
    hanaProjects {
      name
      budget
      company_id
      hanaCompanies {
        name
        revenue
        hanaDepartments {
          name
          budget
          hanaEmployees {
            first_name
            salary
            hanaProjectAssignments {
              role
              allocation_percentage
              hourly_rate
            }
          }
        }
      }
    }
  }
}
```

### 5-Level Deep Query: Financial Chain
```graphql
{
  hanaInvoices(where: { status: { eq: "PENDING" } }, limit: 30) {
    id
    invoice_number
    total_amount
    hanaProjects {
      name
      project_manager_id
      hanaEmployees {
        first_name
        last_name
        hanaDepartments {
          name
          budget
          hanaCompanies {
            name
            industry
            revenue
          }
        }
      }
    }
  }
}
```

### Extreme Deep Traversal (5 Levels)
```graphql
{
  hanaCompanies(where: { revenue: { gte: 1000000 } }, limit: 10) {
    name
    industry
    revenue
    hanaDepartments {
      name
      budget
      hanaEmployees {
        first_name
        salary
        hanaProjects {
          name
          budget
          hanaTimeEntries {
            hours_worked
            entry_date
          }
        }
      }
    }
  }
}
```

## Views (Read-only)

### Active Customers View
```graphql
{
  hanaActiveCustomers {
    customer_id
    first_name
    last_name
    email
    create_date
  }
}
```

### Enhanced Types Summary View
```graphql
{
  hanaEnhancedTypesSummary {
    id
    name
    json_name
    array_size
    created_date
  }
}
```

## Mutations

### Create Customer
```graphql
mutation {
  createHanaCustomer(input: {
    first_name: "NEW"
    last_name: "CUSTOMER"
    email: "new@example.com"
    active: true
  }) {
    customer_id
    first_name
    last_name
    email
    active
  }
}
```

### Update Customer
```graphql
mutation {
  updateHanaCustomer(
    where: { customer_id: { eq: 1 } }
    input: { email: "updated@example.com" }
  ) {
    customer_id
    first_name
    last_name
    email
  }
}
```

## Advanced Filtering

### Date Range Filter
```graphql
{
  hanaCustomer(where: {
    create_date: {
      gte: "2006-01-01"
      lt: "2008-01-01"
    }
  }) {
    customer_id
    first_name
    create_date
  }
}
```

### String Contains Filter
```graphql
{
  hanaCustomer(where: {
    email: { contains: "@example.com" }
  }) {
    customer_id
    first_name
    email
  }
}
```

### IN Array Filter
```graphql
{
  hanaCustomer(where: {
    customer_id: { in: [1, 2, 3] }
  }) {
    customer_id
    first_name
    last_name
  }
}
```

## Pagination

### Limit and Offset
```graphql
{
  hanaCustomer(limit: 5, offset: 2) {
    customer_id
    first_name
    last_name
  }
}
```

### Ordering
```graphql
{
  hanaCustomer(
    orderBy: { customer_id: ASC }
    limit: 5
  ) {
    customer_id
    first_name
    last_name
  }
}
```

### Connection-based Pagination
```graphql
{
  hanaCustomerConnection(first: 3) {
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
  }
}
```

## Schema Introspection

### Available Types
```graphql
{
  __schema {
    types {
      name
      kind
    }
  }
}
```

### Query Type Fields
```graphql
{
  __schema {
    queryType {
      fields {
        name
        type {
          name
          kind
        }
      }
    }
  }
}
```

---

## Testing with Make Commands

You can test these queries using the Makefile after running the E2E setup:

```bash
# Start the E2E environment (keeps it running)
make dev

# Test with curl (the sample project is e2e-test; see the README for the permissions it serves)
curl -X POST http://localhost:10000/e2e-test/graphql \
  -H "Content-Type: application/json" \
  -d '{"query": "{ hanaCustomer { customer_id first_name last_name } }"}'

# Test enhanced types
curl -X POST http://localhost:10000/e2e-test/graphql \
  -H "Content-Type: application/json" \
  -d '{"query": "{ hanaEnhancedTypes { id name json_col int_array } }"}'

# Cleanup when done
make clean
``` 