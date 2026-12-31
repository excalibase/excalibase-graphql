# Enhanced PostgreSQL Types Support

Excalibase GraphQL provides support for enhanced PostgreSQL data types, significantly expanding beyond basic types to include JSON/JSONB, arrays, enhanced datetime, network types, binary data, and XML.

## 🎯 Overview

Enhanced PostgreSQL Types support transforms how you work with modern PostgreSQL features through GraphQL. This implementation provides:

- **Custom GraphQL Scalars** for PostgreSQL-specific types
- **Advanced Filtering Operations** for enhanced types
- **Type-Safe GraphQL Schema Generation** 
- **Tests on a real PostgreSQL** for the column types

## 📋 Supported Enhanced Types

### Custom PostgreSQL Types ✅ 🆕

**PostgreSQL Types**: `ENUM`, `COMPOSITE`  
**GraphQL Mapping**: Custom GraphQL enum and object types  
**Status**: ✅ Complete with full schema generation and data operations

```sql
-- Database Schema - Custom Enum Type
CREATE TYPE order_status AS ENUM ('pending', 'processing', 'shipped', 'delivered', 'cancelled');

-- Database Schema - Custom Composite Type  
CREATE TYPE address AS (
    street TEXT,
    city TEXT,
    state TEXT,
    zip_code TEXT,
    country TEXT
);

-- Table using custom types
CREATE TABLE orders (
    id SERIAL PRIMARY KEY,
    status order_status,
    shipping_address address,
    billing_address address
);
```

```graphql
# GraphQL Schema (Auto-generated)
enum HanaOrderStatus {
  pending
  processing  
  shipped
  delivered
  cancelled
}

type HanaAddress {
  street: String
  city: String
  state: String
  zip_code: String
  country: String
}

type HanaOrders {
  id: Int!
  status: HanaOrderStatus
  shipping_address: HanaAddress
  billing_address: HanaAddress
}

# Input types for mutations
input HanaAddress_Input {
  street: String
  city: String
  state: String
  zip_code: String
  country: String
}

input HanaOrders_CreateInput {
  status: HanaOrderStatus
  shipping_address: HanaAddress_Input
  billing_address: HanaAddress_Input
}
```

**Key Features:**
- ✅ Automatic enum detection and GraphQL enum generation
- ✅ Composite type reflection with nested attribute mapping
- ✅ Full CRUD operations with custom type validation
- ✅ Input type generation for mutations
- ✅ Type coercion and serialization
- ✅ Custom type array support (`order_status[]`, `address[]`)
- ✅ Nested composite type references
- ✅ Comprehensive error handling and validation

**Usage Examples:**
```graphql
# Query with enum filtering
{
  hanaOrders(where: { status: { eq: shipped } }) {
    id
    status
    shipping_address {
      street
      city
      state
    }
  }
}

# Create with custom types
mutation {
  createHanaOrders(input: {
    status: pending
    shipping_address: {
      street: "123 Main St"
      city: "New York"
      state: "NY"
      zip_code: "10001"
      country: "USA"
    }
  }) {
    id
    status
    shipping_address {
      street
      city
    }
  }
}

# Update with partial composite type
mutation {
  updateHanaOrders(where: { id: { eq: 1 } }, input: {
    status: shipped
    shipping_address: {
      street: "456 Oak Ave"  # Only update street, keep other fields
    }
  }) {
    id
    status
    shipping_address {
      street
      city
      state
    }
  }
}
```

### JSON and JSONB Types ✅ 🆕

**PostgreSQL Types**: `JSON`, `JSONB`  
**GraphQL Mapping**: Enhanced `JSON` scalar with **direct object support**  
**Status**: ✅ Complete with advanced filtering and natural GraphQL syntax

```sql
-- Database Schema
CREATE TABLE users (
    id SERIAL PRIMARY KEY,
    profile JSON,
    preferences JSONB,
    metadata JSONB
);
```

```graphql
# GraphQL Schema (Auto-generated)
type users {
  id: Int!
  profile: JSON
  preferences: JSON  
  metadata: JSON
}

input JSONFilter {
  eq: JSON
  neq: JSON
  hasKey: String
  hasKeys: [String]
  contains: JSON
  containedBy: JSON
  hasAnyKeys: [String]
  isNull: Boolean
  isNotNull: Boolean
}
```

**🆕 Enhanced Key Features:**
- ✅ **Direct GraphQL object input** - Use natural object syntax instead of JSON strings
- ✅ **Array and primitive support** - Accepts arrays `[1,2,3]` and primitives `42`, `true`
- ✅ **Backward compatibility** - JSON strings continue to work as before
- ✅ **Real-time validation** - JSON syntax validated during parsing
- ✅ **Type-safe operations** - Full GraphQL type safety for JSON data
- ✅ JSON key operations (`hasKey`, `hasKeys`, `hasAnyKeys`)
- ✅ Containment operations (`contains`, `containedBy`)
- ✅ Multiple key checking (`hasKeys`)
- ✅ Safe JSON parsing and validation
- ✅ Comprehensive error handling

**🆕 Enhanced Usage Examples:**

```graphql
# NEW: Direct GraphQL object syntax (recommended)
mutation {
  createHanaUsers(input: {
    name: "Alice Johnson"
    profile: {
      age: 28
      location: "New York"
      preferences: {
        theme: "dark"
        notifications: true
      }
      skills: ["GraphQL", "PostgreSQL", "Java"]
      score: 95.5
      verified: true
    }
    metadata: {
      source: "registration"
      campaign: "spring2024"
      features: ["premium", "beta"]
    }
  }) {
    id
    profile
    metadata
  }
}

# Backward compatible: JSON string input (still works)
mutation {
  createHanaUsers(input: {
    name: "Bob Smith"
    profile: "{\"age\": 35, \"city\": \"Boston\"}"
    metadata: "{\"plan\": \"basic\"}"
  }) {
    id
    profile
  }
}

# Mixed usage: Objects, arrays, and primitives
mutation {
  createHanaUsers(input: {
    profile: {
      settings: { notifications: false }
      tags: ["developer", "senior"]
      rating: 4.8
      active: true
    }
  }) {
    id
    profile
  }
}
```

### Array Types ✅ 🆕

**PostgreSQL Types**: `INTEGER[]`, `TEXT[]`, `BOOLEAN[]`, etc.  
**GraphQL Mapping**: GraphQL List types `[Int]`, `[String]`, `[Boolean]`  
**Status**: ✅ Complete with **proper PGArray to List mapping** and array-specific filtering

```sql
-- Database Schema
CREATE TABLE posts (
    id SERIAL PRIMARY KEY,
    categories TEXT[],
    tag_ids INTEGER[],
    flags BOOLEAN[],
    json_array JSON[]    -- Arrays of JSON objects also supported
);
```

```graphql
# GraphQL Schema (Auto-generated)
type posts {
  id: Int!
  categories: [String]
  tag_ids: [Int]
  flags: [Boolean]
  json_array: [JSON]   # Arrays work with enhanced JSON scalar
}

# Array filtering uses base type filters
input posts_Filter {
  categories: StringFilter  # Array of strings uses StringFilter
  tag_ids: IntFilter       # Array of integers uses IntFilter
  flags: BooleanFilter     # Array of booleans uses BooleanFilter
  json_array: JSONFilter   # Array of JSON uses JSONFilter
}
```

**🆕 Enhanced Key Features:**
- ✅ **Fixed PGArray Mapping** - PostgreSQL PGArray objects now properly convert to GraphQL Lists
- ✅ **All Array Types Supported** - Regular arrays (`int[]`, `text[]`) and custom type arrays
- ✅ **Natural Array Input** - Use GraphQL array syntax `[1, 2, 3]` directly
- ✅ **Type-Safe Element Conversion** - Each array element properly typed
- ✅ Automatic array detection (looks for `[]` suffix)
- ✅ GraphQL List type generation
- ✅ Element-type specific filtering
- ✅ Array containment operations
- ✅ Proper array serialization/deserialization

**🆕 Enhanced Usage Examples:**

```graphql
# Direct array input syntax (natural GraphQL)
mutation {
  createHanaPosts(input: {
    title: "GraphQL Arrays"
    categories: ["technology", "databases", "graphql"]
    tag_ids: [1, 5, 12, 23]
    flags: [true, false, true]
    json_array: [
      { type: "metadata", value: "production" },
      { type: "priority", value: "high" }
    ]
  }) {
    id
    categories
    tag_ids
    flags
    json_array
  }
}

# Query with array filtering
{
  hanaPosts(where: {
    categories: { contains: "graphql" }
    tag_ids: { in: [1, 2, 3] }
    flags: { eq: true }
  }) {
    title
    categories
    tag_ids
    flags
  }
}

# Arrays work with custom types too
mutation {
  createHanaCustomData(input: {
    enum_array: [active, pending, completed]      # Array of custom enums
    composite_array: [                            # Array of custom composite types
      { name: "Item 1", value: 100 },
      { name: "Item 2", value: 200 }
    ]
  }) {
    id
    enum_array
    composite_array
  }
}
```

**🔧 Technical Implementation:**
The array mapping enhancement specifically addresses the PostgreSQL JDBC driver returning `PGArray` objects, which are now automatically converted to Java `List` objects that GraphQL expects. This works for:
- Regular PostgreSQL arrays (`integer[]`, `text[]`, `boolean[]`, etc.)
- Custom type arrays (`my_enum[]`, `my_composite[]`)
- JSON arrays (`json[]`, `jsonb[]`)
- All array types in query results and mutations

### Enhanced DateTime Types ✅

**PostgreSQL Types**: `TIMESTAMPTZ`, `TIMETZ`, `INTERVAL`  
**GraphQL Mapping**: `String` with enhanced parsing  
**Status**: ✅ Complete with timezone support

```sql
-- Database Schema  
CREATE TABLE events (
    id SERIAL PRIMARY KEY,
    start_time TIMESTAMPTZ,
    daily_time TIMETZ,
    duration INTERVAL,
    created_at TIMESTAMPTZ DEFAULT NOW()
);
```

```graphql
# GraphQL Schema (Auto-generated)
type events {
  id: Int!
  start_time: String      # TIMESTAMPTZ
  daily_time: String      # TIMETZ  
  duration: String        # INTERVAL
  created_at: String      # TIMESTAMPTZ
}

# Enhanced datetime filtering
input DateTimeFilter {
  eq: String
  neq: String
  gt: String
  gte: String
  lt: String
  lte: String
  isNull: Boolean
  isNotNull: Boolean
}
```

**Key Features:**
- ✅ Timezone-aware timestamp handling
- ✅ Multiple datetime format support
- ✅ Interval type parsing
- ✅ ISO 8601 compatibility
- ✅ Enhanced date filtering operations

**Supported Formats:**
- `"2023-12-25"` (yyyy-MM-dd)
- `"2023-12-25 14:30:00"` (yyyy-MM-dd HH:mm:ss)
- `"2023-12-25T14:30:00Z"` (ISO 8601)
- `"2023-12-25T14:30:00+05:00"` (ISO 8601 with timezone)

### Network Types ✅

**PostgreSQL Types**: `INET`, `CIDR`, `MACADDR`, `MACADDR8`  
**GraphQL Mapping**: `String` with validation  
**Status**: ✅ Complete with network-specific filtering

```sql
-- Database Schema
CREATE TABLE servers (
    id SERIAL PRIMARY KEY,
    ip_address INET,
    network CIDR,
    mac_address MACADDR,
    mac_address_v8 MACADDR8
);
```

```graphql
# GraphQL Schema (Auto-generated)
type servers {
  id: Int!
  ip_address: String      # INET
  network: String         # CIDR
  mac_address: String     # MACADDR
  mac_address_v8: String  # MACADDR8
}

# Network type filtering
input StringFilter {
  eq: String
  neq: String
  like: String           # Pattern matching for IP ranges
  startsWith: String     # Network prefix matching
  endsWith: String
  contains: String
  isNull: Boolean
  isNotNull: Boolean
}
```

**Key Features:**
- ✅ IP address validation and formatting
- ✅ CIDR block support
- ✅ MAC address validation (both 6 and 8 byte)
- ✅ Network pattern matching
- ✅ Range-based filtering

### Precision Numeric Types ✅

**PostgreSQL Types**: `NUMERIC(precision,scale)`, `BIT`, `VARBIT`  
**GraphQL Mapping**: `Float` or `String` based on type  
**Status**: ✅ Complete with precision handling

```sql
-- Database Schema
CREATE TABLE financial (
    id SERIAL PRIMARY KEY,
    price NUMERIC(10,2),

    flags BIT(8),
    variable_bits VARBIT(16)
);
```

```graphql
# GraphQL Schema (Auto-generated)
type financial {
  id: Int!
  price: BigDecimal      # NUMERIC(10,2), sent as a string
  
  flags: String          # BIT(8)
  variable_bits: String  # VARBIT(16)
}
```

**Key Features:**
- ✅ Precision and scale parsing from metadata

- ✅ Bit string handling
- ✅ Variable-length bit string support

### Binary and XML Types ✅

**PostgreSQL Types**: `BYTEA`, `XML`  
**GraphQL Mapping**: `String` (hex-encoded for BYTEA)  
**Status**: ✅ Complete with proper encoding

```sql
-- Database Schema
CREATE TABLE documents (
    id SERIAL PRIMARY KEY,
    file_data BYTEA,
    metadata XML,
    signature BYTEA
);
```

```graphql
# GraphQL Schema (Auto-generated)
type documents {
  id: Int!
  file_data: String      # BYTEA (hex-encoded)
  metadata: String       # XML
  signature: String      # BYTEA (hex-encoded)
}
```

**Key Features:**
- ✅ Binary data hex encoding/decoding
- ✅ XML document storage and retrieval
- ✅ Proper content-type handling
- ✅ Size validation and limits

## 🔧 How types are mapped

The engine reflects the database catalogs when it starts (and again when it sees a schema change, see
[Schema changes](../deploy/standalone.md#schema-changes)) and builds the GraphQL schema from what it finds:

- A custom **enum** becomes a GraphQL enum, and a **composite** type becomes an object type with one field per
  attribute.
- `json` and `jsonb` columns use the `JSON` scalar. It reads and writes JSON objects, arrays, strings and numbers.
- An **array** column (`type[]`) becomes a GraphQL list of the element type.
- Date and time types, network types (`inet`, `cidr`, `macaddr`, `macaddr8`), `numeric` and `xml` are strings;
  `bytea` is a hex string (`\x...`).
- The filter inputs a column gets depend on its type and on what the database can run; see the
  [PostgreSQL](../databases/postgresql.md) page and the [compatibility matrix](../database-compatibility.md).

## 🎯 Advanced Filtering Examples

### JSON Operations

```graphql
# Check if profile has preferences key
{
  hanaUsers(where: { profile: { hasKey: "preferences" } }) {
    id name profile
  }
}

# JSON containment
{
  hanaUsers(where: { 
    preferences: { contains: "{\"theme\": \"dark\"}" }
  }) {
    id name preferences
  }
}

# JSON path checks are REST only (`jsonpath`, see the REST filtering page)

# Multiple JSON operations
{
  hanaUsers(where: {
    profile: {
      hasKey: "settings"
      contains: "{\"active\": true}"
      hasKeys: ["name", "email"]
    }
  }) {
    id name profile
  }
}
```

### Array Operations

```graphql
# Array contains element
{
  hanaPosts(where: { categories: { contains: "postgresql" } }) {
    title categories
  }
}

# Multiple array conditions
{
  hanaUsers(where: {
    skills: { contains: "java" }
    interests: { contains: "databases" }
  }) {
    name skills interests
  }
}
```

### Enhanced DateTime Operations

```graphql
# Timezone-aware filtering
{
  hanaEvents(where: {
    start_time: { 
      gte: "2023-12-01T00:00:00Z"
      lt: "2024-01-01T00:00:00Z"
    }
  }) {
    name start_time duration
  }
}

# Time interval filtering
{
  hanaSessions(where: {
    duration: { gt: "2 hours" }
  }) {
    user_id duration
  }
}
```

### Network Type Operations

```graphql
# IP address range filtering
{
  hanaServers(where: {
    ip_address: { like: "192.168.%" }
    network: { startsWith: "10." }
  }) {
    hostname ip_address network
  }
}

# MAC address pattern matching
{
  hanaDevices(where: {
    mac_address: { startsWith: "08:00:27" }
  }) {
    name mac_address
  }
}
```

### Complex Mixed Operations

```graphql
{
  hanaUsers(
    where: {
      profile: { hasKey: "subscription" }
      tags: { contains: "premium" }
      last_login: { gte: "2023-12-01T00:00:00Z" }
      ip_address: { like: "192.168.%" }
    }
    or: [
      { metadata: { hasKey: "admin" } },
      { permissions: { contains: "moderator" } }
    ]
  ) {
    id name profile tags last_login ip_address metadata
  }
}
```

## 🧪 Tests

The column types are covered by tests that run on a real PostgreSQL: for example `ColumnTypesContract`,
`ArrayColumnsIntegrationTest` (arrays) and `JsonFilterIntegrationTest` (JSON filters). See [Testing](../testing.md).

## 🔐 Safety

Filter values and written values are always sent to the database as bound parameters, never pasted into the SQL
text. A value the column's type cannot hold is refused with `invalid_value` and the column's name; see
[Error handling](../graphql/filtering.md#error-handling).

## 🚀 Upgrading

Enhanced types need no setting: the engine detects them and maps them. There is no configuration to turn a type
family on or off.
