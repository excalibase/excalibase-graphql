# Installation Guide

## Prerequisites

- Docker and Docker Compose
- (Local dev only) Java 25 and Maven 3.9+

---

## Option 1: Docker (Recommended)

### PostgreSQL Stack

```bash
git clone https://github.com/excalibase/excalibase-graphql.git
cd excalibase-graphql
docker compose up -d
```

API available at **http://localhost:10000/{projectId}/graphql** (routes are project-scoped). The sample project is
`e2e-test`, so try `http://localhost:10000/e2e-test/graphql`.

The stack starts PostgreSQL (with the pgvector extension), NATS, the watcher, a mock control plane that serves the
sample project's permissions, the auth service and GraphiQL (http://localhost:20000). The engine pulls the
`excalibase/excalibase-graphql` image. The sample permissions let anonymous callers read some tables; a table with
no permission for a role is invisible to it.

The GraphiQL image in `docker-compose.yml` is built for arm64 only; on an x86 machine it does not start, so use any
GraphQL client against the endpoint above.

### MySQL Stack

```bash
docker compose -f docker-compose.mysql.yml up -d
```

API available at **http://localhost:10001/{projectId}/graphql** (routes are project-scoped). This stack serves one
project, `e2e-test`, with authentication off for local use, so try `http://localhost:10001/e2e-test/graphql`.
GraphiQL is at http://localhost:20001.

### Check Status

```bash
docker compose ps
docker compose logs -f excalibase-app
```

---

## What's Included

Both stacks start with sample data so you can query immediately.

### PostgreSQL (`docker-compose.yml`)

- **Image:** `pgvector/pgvector:pg15` on port 5432
- **Database/Schema:** `hana`
- **Credentials:** `hana001` / `password123`
- Other sample schemas: `complex`, `shopify`, `kanban` and `clinic`

Sample tables in `hana`:
- `users`, `posts`, `comments`, `tasks` — blog-style demo data with custom enum/composite types
- `customer`, `orders`, `products`, `order_items` — e-commerce data with FK relationships
- `enhanced_types` — JSON/JSONB, arrays, INET, CIDR, MACADDR, BYTEA, XML, TIMESTAMPTZ
- `wallets` — for tracked function testing
- `rls_orders` — Row-Level Security demo table

Views: `active_customers`, `posts_with_authors`, `enhanced_types_summary` (materialized)

Stored procedures: `get_customer_order_count`, `transfer_funds` (the engine reflects them but never exposes procedures)

### MySQL (`docker-compose.mysql.yml`)

- **Image:** `mysql:8.4`, published on host port 3336
- **Database:** `hana`
- **Credentials:** `app_user` / `password123` (root password `rootpassword123`)

Sample tables: `customer`, `orders`, `product`, `task` (ENUM columns), `product_detail` (JSON columns), `article` (text for full-text search), `wallets`

Views: `active_customers`, `orders_summary`, `high_value_orders`

Stored procedures: `get_customer_order_count`, `transfer_funds` (the engine reflects them but never exposes procedures)

---

## Sample Queries

### Basic Query

```graphql
{
  hanaUsers {
    id
    username
    email
    role
  }
}
```

### With Filtering and Relationships

```graphql
{
  hanaPosts(where: { published: { eq: true } }, orderBy: { created_at: ASC }) {
    id
    title
    author_id
    hanaAuthor {
      username
      first_name
    }
  }
}
```

### Custom Enum and Composite Types (PostgreSQL)

```graphql
{
  hanaUsers {
    id
    username
    role             # user_role enum: admin, moderator, user, guest
    shipping_address # address composite type
    contact          # contact_info composite type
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

### Tracked function

Functions are reachable only when the project tracks them ([Functions](features/functions.md)).
The e2e fixture tracks `hana.transfer_between_wallets` for the `user` role, so send a token for that role; a request
with no token does not see the field. The sample auth service (port 24000) issues one once you register and log in at
`http://localhost:24000/auth/e2e-org/e2e-test/register` and `.../login` (`{"email", "password"}`; `register` also takes
`fullName`); send the `accessToken` it returns as `Authorization: Bearer <accessToken>`:

```graphql
mutation {
  hanaTransferBetweenWallets(p_from: 1, p_to: 2, p_amount: 100.00) { wallet_id balance }
}
```

---

## Option 2: Local Development

1. **Configure the database** with environment variables (or in
   `modules/excalibase-graphql-api/src/main/resources/application.yml`). A single database needs its URL, user and
   password; there is no built-in default:

    ```bash
    export SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/hana   # also accepted: POSTGRES_URL
    export SPRING_DATASOURCE_USERNAME=hana001                            # POSTGRES_USER
    export SPRING_DATASOURCE_PASSWORD=password123                        # POSTGRES_PASSWORD
    export APP_DATABASE_TYPE=postgres                                    # or: mysql
    export APP_PROJECT_ID=e2e-test    # the one project this engine serves
    export APP_SECURITY_JWT_ENABLED=false APP_SECURITY_INSECURE_DEV_MODE=true   # local use only
    ```

   The engine listens on port 10000 (`SERVER_PORT`). With authentication on, give it a token issuer
   (`APP_SECURITY_AUTH_JWKS_URL` or `APP_AUTH_*`) and a permission source; see
   [Run the engine on your own](deploy/standalone.md).

2. **Build and run** (Java 25 and Maven):

    ```bash
    mvn clean package -DskipTests
    java -jar modules/excalibase-graphql-api/target/excalibase-graphql-api-0.0.1-SNAPSHOT.jar
    ```

---

## Option 3: Native Binary (GraalVM)

Pull the pre-built native image for a fast start and a small memory footprint:

```bash
docker pull excalibase/excalibase-graphql:native
```

Or build it locally (requires GraalVM JDK 25):

```bash
make build-native         # the binary is modules/excalibase-graphql-api/target/excalibase-graphql-api
```

---

## Common Commands

```bash
# Stop everything
docker compose down

# Reset data (removes volumes)
docker compose down -v && docker compose up -d

# View logs
docker compose logs -f excalibase-app

# Connect to PostgreSQL directly
docker compose exec postgres psql -U hana001 -d hana

# Connect to MySQL directly
docker compose -f docker-compose.mysql.yml exec mysql mysql -u app_user -ppassword123 hana
```

---

## Troubleshooting

**App won't start** — check that the database container is healthy before the app starts:
```bash
docker compose ps   # both containers should show "healthy" or "Up"
```

**Empty GraphQL schema** — the app builds the schema from the database at startup. If the DB wasn't ready, restart the app:
```bash
docker compose restart excalibase-app
```

**Port conflict** — edit the host port mapping in `docker-compose.yml`:
```yaml
ports:
  - "9000:10000"   # change 9000 to any free port
```

---

## Next Steps

- [API Reference →](graphql/index.md) — full schema documentation
- [Filtering →](graphql/filtering.md) — all filter operators with examples
- [MySQL Support →](features/mysql.md) — MySQL-specific guide
- [Functions →](features/functions.md) — calling tracked functions from GraphQL and REST
- [Subscriptions →](features/subscriptions.md) — real-time CDC subscriptions (PostgreSQL; MySQL in Beta)
