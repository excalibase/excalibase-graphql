# Real-Time Subscriptions

Excalibase GraphQL provides **real-time data updates** through GraphQL subscriptions powered by [excalibase-watcher](https://github.com/excalibase/excalibase-watcher), NATS JetStream, and WebSocket connections.

## Overview

Real-time subscriptions allow clients to receive instant notifications when database table data changes. Instead of polling for updates, clients establish WebSocket connections and receive events for INSERT, UPDATE, and DELETE operations as they occur.

<div class="feature-grid">
<div class="feature-card">
<h3>Change Data Capture</h3>
<p><a href="https://github.com/excalibase/excalibase-watcher">excalibase-watcher</a> captures database changes via logical replication (PostgreSQL) or binlog (MySQL) and publishes them to NATS JetStream.</p>
</div>

<div class="feature-card">
<h3>NATS JetStream</h3>
<p>Durable, fan-out message streaming ensures every excalibase-graphql pod receives every CDC event — no duplicate replication slots.</p>
</div>

<div class="feature-card">
<h3>WebSocket Transport</h3>
<p>Standards-compliant <code>graphql-transport-ws</code> protocol for reliable, persistent connections.</p>
</div>

<div class="feature-card">
<h3>DDL Auto-Refresh</h3>
<p>Schema changes (CREATE TABLE, ALTER TABLE, etc.) are detected via DDL events and automatically invalidate the GraphQL schema cache — no restart needed.</p>
</div>
</div>

## Architecture

```mermaid
graph LR
    A[Database Change] --> B[WAL / Binlog]
    B --> C[excalibase-watcher]
    C --> D[NATS JetStream]
    D --> E[NatsCDCService]
    E --> F[WebSocket Handler]
    F --> G[GraphQL Client]

    style A fill:#e1f5fe
    style C fill:#fff3e0
    style D fill:#fce4ec
    style G fill:#e8f5e8
```

1. **Database Changes**: INSERT, UPDATE, DELETE operations occur in your database
2. **WAL / Binlog**: The database writes changes to its write-ahead log (PostgreSQL) or binary log (MySQL)
3. **excalibase-watcher**: A standalone CDC server that owns the replication slot / binlog connection and publishes events to NATS JetStream on subjects like `cdc.{schema}.{table}` (DML) and `cdc.{schema}._ddl` (DDL)
4. **NATS JetStream**: Distributes CDC events to all excalibase-graphql pods using ephemeral consumers with `DeliverPolicy.New` (fan-out)
5. **NatsCDCService**: Routes DML events to per-table Reactor Sinks; DDL events trigger schema cache invalidation
6. **WebSocket Delivery**: Events are delivered to subscribed clients via `graphql-transport-ws` WebSocket
7. **Client Processing**: GraphQL clients receive and process real-time updates

### Why excalibase-watcher?

In the previous architecture, each excalibase-graphql pod held its own replication slot / binlog connection. When scaling horizontally, this caused **duplicate CDC events** — pod A and pod B both captured the same change. By moving CDC ownership to a single watcher instance that publishes to NATS, every pod receives every event exactly once through fan-out delivery.

See [excalibase-watcher on GitHub](https://github.com/excalibase/excalibase-watcher) and [excalibase-watcher on Docker Hub](https://hub.docker.com/r/excalibase/excalibase-watcher).

## Supported Databases

| Database | CDC Method | Status |
|----------|-----------|--------|
| **PostgreSQL** | Logical replication (pgoutput) | Supported |
| **MySQL** (Alpha) | Binary log (binlog) | Supported for one configured database; not yet for [projects from a control plane](#mysql) |
| **DocumentDB** | Logical replication of DocumentDB's own data tables | Engine side ready; delivers once the watcher's `documentdb` mode and the platform's setup ship |
| **MongoDB** (a real MongoDB server) | none | Refused: `surface_not_served` |

### MySQL

MySQL is in Alpha. Live updates work when the engine serves one configured database (`spring.datasource.url`) with your
own watcher on it. They do **not** work yet for a MySQL project of a multi-tenant engine, one whose database comes from
a control plane (`app.security.multi-tenant.provisioning-url`): no watcher runs for it. There the schema has no
`<field>Changes` subscriptions, and a subscription on `/graphql` or `/api/v1/realtime` is refused at once:

```
realtime_unavailable: live updates are not available for MySQL yet; ask the REST API regularly instead.
```

Queries and mutations are not affected, nor are the PostgreSQL and DocumentDB projects of the same engine. The rest of
this section is about the one configured database.

MySQL streams through the same watcher, NATS subjects and `<field>Changes` subscriptions as PostgreSQL, and every
change passes the subscriber's select permission exactly as a read does: the rows the role may not see, and the
columns it may not read, never reach it.

The server must keep a row-format binlog with whole rows:

```sql
-- my.cnf: log_bin=mysql-bin, binlog_format=ROW, binlog_row_image=FULL,
--         gtid_mode=ON, enforce_gtid_consistency=ON
SELECT @@log_bin, @@binlog_format, @@binlog_row_image;
```

The engine checks `log_bin`, `binlog_format=ROW`, `binlog_row_image=FULL`, `gtid_mode=ON`, `enforce_gtid_consistency=ON`
and an empty `binlog_row_value_options`, so a wrong setting is refused loudly instead of delivering nothing. The check
runs when the engine starts and when a subscription opens:

- With `app.nats.enabled=true` and a configured database, it **refuses to start** and names every setting to fix.
  A database that is down at start is not judged then.
- Every subscription is checked as it opens (a sound answer is kept for a minute, a refusal never). A setting changed
  while subscriptions are already open is not noticed by them. The client is told only `realtime_unavailable`; the
  settings to fix are in the engine log (`realtime_refused`).

`binlog_row_image=FULL` matters for security, not only for completeness: a DELETE, or the old image of an UPDATE,
is judged by the permission filter from the image alone, since the row is gone. This is why the engine
refuses anything but FULL when a subscription opens. Do not change `binlog_row_image` while subscriptions are open:
the watcher writes a column a minimal image leaves out as `null`, and the engine cannot tell that from a real NULL.

**Least privilege.** Create a separate login for the watcher; the engine's own data login needs none of this:

```sql
CREATE USER 'cdc'@'%' IDENTIFIED BY '...' REQUIRE SSL;
GRANT REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'cdc'@'%';
GRANT SELECT ON shop.* TO 'cdc'@'%';
```

The watcher checks its own grants at start (`REPLICATION SLAVE`, `REPLICATION CLIENT` on `*.*`, `SELECT` on the
watched schema) and refuses to start, listing what is missing. Give the engine's data login no `REPLICATION`
privilege: the binlog holds every row of every table, which would bypass the row permissions.

### DocumentDB

DocumentDB does not serve MongoDB change streams, so changes are read where it keeps documents: the PostgreSQL tables
under it, by the same watcher (its `documentdb` mode) and the same NATS subjects. A change arrives with the database name
as its schema, the collection as its table and the document as canonical extended JSON; an UPDATE carries both images.
The engine serves it with `app.database-type=documentdb`; there is no engine flag.

- **Subscriptions.** Each collection the role may read has `<collection>Changes` in the schema, under the collection's
  own name (`orderItems` gives `orderItemsChanges`; nothing is snake_cased). On `/api/v1/realtime`, `collection` is the
  collection's name and `schema` the database's name, or no schema.
- **Who sees what.** Every image is judged in memory by the same select rule a read applies, with the semantics the
  database's own read has: an insert by the new document, a delete by the removed one, an update by each image on its
  own, so a document that leaves the subscriber's rule shows only its old image, and one that enters it only its new one.
  Only the columns the role may read are sent, as a query shows them (`id` for `_id`, dates as ISO-8601, ids as hex),
  and masked columns are `null`. The service role is judged by no rule and still sees only declared fields.
- **Exact semantics.** A missing field and a stored `null` are both null; a comparison never matches either, and
  `_is_null` matches both. Numbers compare by value across int, long, double and decimal; any other value only with a
  value of its own type; strings by their bytes. An array never satisfies a rule. Two cases are never delivered at all,
  where a read might return the document: a judged field holding `NaN`, and a decimal judged by `_in` / `_nin`
  (DocumentDB's `$in` disagrees with its own `$eq` for decimals). A rule outside the served subset delivers nothing and
  is logged once (`document_change_condition_unsupported`). A test runs every operator on every type, missing and null
  included, against a real DocumentDB read and requires the same documents.
- **Whole images.** A delete, and the old side of an update, can be judged only from the whole document. The platform
  sets `REPLICA IDENTITY FULL` on every DocumentDB data table; a table without it delivers inserts only, because the
  watcher withholds any change whose old image is incomplete. The engine never sees a partial image.
- **The database name** must not be a reserved schema (`auth`, `excalibase`, `excalibase_meta` or
  `app.reserved-schemas`): its changes would be dropped, so the engine refuses to start with such a database.
- A collection with a dot in its name (`fs.files`) cannot be subscribed to: a served collection's name must be
  letters, digits and underscore, starting with a letter, so such a collection cannot be declared. The watcher still
  publishes its changes, with the dot as `_` in the NATS subject, and the engine reads the tenant from either form.
- **Rows and documents stay apart.** A project's row and document changes share its NATS subjects
  (`cdc.<project>.<schema or database>.<table or collection>`), so the watcher marks each document change with
  `"kind":"document"`. A document subscription receives only those, and a row subscription never does: a SQL table
  named like a database and collection cannot reach a document subscriber. A watcher that predates the mark delivers no
  document change at all, so the watcher must be at least the release that adds it.
- `TRUNCATE` and dropping a collection deliver nothing, as on PostgreSQL and MySQL.
- Cost: with FULL images, every update and delete writes the whole old document to the write-ahead log.

## GraphQL Schema

Every table the caller's role can select (views excluded) has a `<field>Changes`
subscription, and introspection reports them under `__schema.subscriptionType`:

```graphql
type Subscription {
  hanaCustomerChanges: ChangeEvent
  hanaOrdersChanges: ChangeEvent
}

type ChangeEvent {
  operation: String   # INSERT, UPDATE, DELETE
  table: String       # the table's name
  data: JSON          # the row, cut to the role's columns; for UPDATE, { old, new }
  timestamp: String   # when the change happened, ISO-8601 UTC (e.g. 2026-10-07T10:00:00Z)
}
```

`<field>` is the table's query field name (`hanaCustomer` for `hana.customer`). A table
of the project's default schema may also be named without its schema prefix
(`customerChanges` for `public.customer`); both receive the same changes. A field that
names no table the role can select is refused with an `error` message instead of
being subscribed silently.

On PostgreSQL, when the database has a publication, a table that is not in it is refused too: `Live updates are not
turned on for this table: <name>`. The publication read is `cdc_watcher_pub` where it exists, otherwise any. Turn live
updates on (add the table to the publication) and subscribe again. A partitioned table that is not listed under its own
name is refused with `Changes cannot be followed on this table: <name>`.

`data` reads like REST and GraphQL queries: timestamp columns arrive as `row_to_json`
writes them (`2026-10-07T10:00:00.123+00:00`), not as the database's text output
(`2026-10-07 10:00:00.123+00`). On the single-tenant path, which serves no permissions,
the row is passed through unchanged.

## Operation Types

### INSERT Events

Full row data is included:

```json
{
  "table": "customer",
  "operation": "INSERT",
  "timestamp": "2026-03-25T07:43:24Z",
  "data": {
    "customer_id": 13,
    "first_name": "John",
    "last_name": "Doe",
    "email": "john.doe@example.com",
    "active": true
  },
  "error": null
}
```

### UPDATE Events

Updated row is nested under `new`. With PostgreSQL `REPLICA IDENTITY DEFAULT`, only the new values are sent (no `old`):

```json
{
  "table": "customer",
  "operation": "UPDATE",
  "timestamp": "2026-03-25T07:43:57Z",
  "data": {
    "new": {
      "customer_id": 13,
      "first_name": "Jane",
      "last_name": "Doe",
      "email": "jane.doe@example.com",
      "active": true
    }
  },
  "error": null
}
```

!!! tip "Getting old values in UPDATE events"
    To include old column values, set `REPLICA IDENTITY FULL` on the table:
    ```sql
    ALTER TABLE customer REPLICA IDENTITY FULL;
    ```

### Filtering an UPDATE (`/api/v1/realtime`)

On the realtime WebSocket (`{"type":"subscribe","collection":"orders","filter":{"status":"active"}}`) an UPDATE
event carries both images, `doc.old` and `doc.new`. The filter is matched against each image, and the event is
delivered if **either** matches. A subscriber therefore also hears when a row leaves its filter (old matched, new
does not) and can keep a filtered list correct. This needs `REPLICA IDENTITY FULL` on the table: with the default,
the old image holds only the primary key, so a row that leaves the filter is not heard (see above). A filter is a convenience, not a security boundary: row-level
permissions are applied before it, so it never reveals a row the caller may not read. GraphQL subscriptions take no
filter.

### DELETE Events

With `REPLICA IDENTITY DEFAULT`, only the primary key is included:

```json
{
  "table": "customer",
  "operation": "DELETE",
  "timestamp": "2026-03-25T07:44:13Z",
  "data": {
    "customer_id": 13
  },
  "error": null
}
```

### TRUNCATE

`TRUNCATE` is **not emitted**, on PostgreSQL or MySQL. The watcher publishes it, and the engine acknowledges it and
drops it: there are no per-row images to filter by permission, so delivering it would tell every subscriber of the
table that rows they may not read once existed. MySQL reports `TRUNCATE TABLE` as a DDL statement, which refreshes
the schema cache and nothing else. A client that keeps a list in sync should re-read it after its own truncate,
or on reconnect.

### HEARTBEAT Events

Sent every 30 seconds by the subscription resolver to keep the WebSocket connection alive. Note: `HEARTBEAT` is not part of the `ChangeOperation` enum — it is injected by the resolver as a plain string.

```json
{
  "table": "customer",
  "operation": "HEARTBEAT",
  "timestamp": "2026-03-25T07:44:30Z",
  "data": null,
  "error": null
}
```

### ERROR Events

Emitted when the CDC stream encounters an error:

```json
{
  "table": "customer",
  "operation": "ERROR",
  "timestamp": "2026-03-25T07:44:45Z",
  "data": {},
  "error": "NATS connection lost"
}
```

## Reconnecting

The engine closes live sockets itself in some cases, and clients should connect and subscribe again after a random wait:

| Close | When |
|---|---|
| `1012` `server_restarting` | this engine copy is stopping (scale-down, update); closes are spread over `app.websocket.shutdown-spread-seconds` (`APP_WEBSOCKET_SHUTDOWN_SPREAD_SECONDS`, default 5, at most 20). Not with `SERVER_SHUTDOWN=immediate`: there is no graceful stop then, and the connection is cut (`1006`) |
| `1012` `permissions_changed` | the project's permissions changed |
| `1012` `changes_missed` | some changes will never be delivered (the replication slot had to be made anew, or this engine lost its place on the bus). Connect again and read the data once. Closes are spread over about 10 seconds, at most once a minute per project |
| `1013` `websocket_limit` | too many live connections |
| `1013` `permissions_unavailable` | the project's permissions, record or database cannot be read just now, or its database is paused or waking; the message before the close names which |
| `1006` (no close frame) | a network fault, or an engine copy that died without stopping |

**Changes made while a client is disconnected are not sent again.** Read the data once after subscribing again. This holds for every live endpoint: GraphQL subscriptions, `/api/v1/realtime`, and DocumentDB change streams through either.

Live connections are limited per engine copy, by default on two CPUs to 128 per project and 25 per client address (`app.websocket.max-per-project-percent` and `max-per-client-percent` of the connection bound). One over is closed with `1013`. After a copy stops, its clients move to the others and count against their limits.

## Client Implementation

### JavaScript/TypeScript (graphql-ws)

Install the required dependencies:
```bash
npm install graphql-ws graphql
```

Basic subscription setup:
```javascript
import { createClient } from 'graphql-ws';

const client = createClient({
  // WebSocket routes are project-scoped, like HTTP: ws://host/{projectId}/graphql
  url: 'ws://localhost:10000/{projectId}/graphql',
});

// Subscribe to customer changes
const subscription = client.iterate({
  query: `
    subscription {
      hanaCustomerChanges {
        table
        operation
        timestamp
        data {
          customer_id
          first_name
          last_name
          email
          active
          new {
            customer_id
            first_name
            last_name
            email
          }
        }
        error
      }
    }
  `
});

for await (const event of subscription) {
  const change = event.data.hanaCustomerChanges;
  console.log(`${change.operation} on ${change.table}:`, change);

  switch (change.operation) {
    case 'INSERT':
      console.log('New customer added:', change.data);
      break;
    case 'UPDATE':
      console.log('Customer updated:', change.data.new);
      break;
    case 'DELETE':
      console.log('Customer deleted:', change.data);
      break;
    case 'HEARTBEAT':
      console.log('Connection alive at', change.timestamp);
      break;
    case 'ERROR':
      console.error('Subscription error:', change.error);
      break;
  }
}
```

### React Hook Example

```typescript
import { useEffect, useState } from 'react';
import { createClient } from 'graphql-ws';

interface CustomerChange {
  table: string;
  operation: string;
  timestamp: string;
  data: any;
  error?: string;
}

export function useCustomerSubscription() {
  const [changes, setChanges] = useState<CustomerChange[]>([]);
  const [connected, setConnected] = useState(false);

  useEffect(() => {
    const client = createClient({
      url: 'ws://localhost:10000/{projectId}/graphql'
    });

    const subscription = client.iterate({
      query: `
        subscription {
          hanaCustomerChanges {
            table
            operation
            timestamp
            data {
              customer_id
              first_name
              last_name
              email
              active
              new { customer_id first_name last_name email }
            }
            error
          }
        }
      `
    });

    const processSubscription = async () => {
      try {
        setConnected(true);
        for await (const event of subscription) {
          const change = event.data.hanaCustomerChanges;
          setChanges(prev => [...prev.slice(-99), change]);
        }
      } catch (error) {
        console.error('Subscription error:', error);
        setConnected(false);
      }
    };

    processSubscription();

    return () => {
      client.dispose();
      setConnected(false);
    };
  }, []);

  return { changes, connected };
}
```

### WebSocket Testing with wscat

For testing and debugging, you can use `wscat` to connect directly:

```bash
# Install wscat if not already installed
npm install -g wscat

# Connect to WebSocket endpoint
wscat -c ws://localhost:10000/{projectId}/graphql -s graphql-transport-ws

# Send connection init
{"type":"connection_init"}

# Send subscription request
{
  "type": "subscribe",
  "id": "customer-sub-1",
  "payload": {
    "query": "subscription { hanaCustomerChanges { table operation timestamp data { customer_id first_name last_name email new { customer_id first_name last_name email } } error } }"
  }
}

# You'll receive events in real-time as they occur
```

## Configuration

### Application Configuration

Configure the NATS CDC consumer in `application.yml` (or with the environment variables shown in the compose example below):

```yaml
app:
  nats:
    enabled: true                    # Enable NATS CDC subscription (default: false)
    url: nats://localhost:4222       # NATS server URL
    stream-name: CDC                 # JetStream stream name (must match watcher config)
    subject-prefix: cdc              # Subject prefix (must match watcher config)
```

### Docker Compose Setup

The repository's `docker-compose.yml` includes all required services. The parts that matter for realtime:

```yaml
services:
  postgres:
    image: pgvector/pgvector:pg15
    command: postgres -c wal_level=logical -c max_replication_slots=10 -c max_wal_senders=10

  nats:
    image: nats:2.10
    command: ["-js", "-m", "8222"]    # JetStream enabled

  nats-init:                          # creates the CDC stream once; the watcher does not create it
    image: natsio/nats-box:0.14.5
    # runs: nats stream add CDC --subjects='cdc.>' ...

  excalibase-watcher:
    image: excalibase/excalibase-watcher-go:<version>
    command: ["--config", "/config/config.yaml"]
    environment:
      WATCHER_POSTGRES_USERNAME: myuser
      WATCHER_POSTGRES_PASSWORD: mypassword
      WATCHER_NATS_URL: nats://nats:4222
    volumes:
      - ./e2e/watcher-go/config.yaml:/config/config.yaml:ro   # database, slot, publication and subject settings

  excalibase-app:
    image: excalibase/excalibase-graphql
    environment:
      APP_NATS_ENABLED: true
      APP_NATS_URL: nats://nats:4222
      APP_NATS_STREAM_NAME: CDC
      APP_NATS_SUBJECT_PREFIX: cdc
    depends_on:
      nats:
        condition: service_healthy
      excalibase-watcher:
        condition: service_started
```

See `e2e/watcher-go/config.yaml` for the watcher's own settings.

### Helm Chart

```yaml
# values.yaml
app:
  nats:
    enabled: true
    url: "nats://nats:4222"
    streamName: "CDC"
    subjectPrefix: "cdc"
```

### PostgreSQL Setup

PostgreSQL logical replication must be enabled for the watcher to connect:

```sql
-- Enable logical replication (requires superuser)
ALTER SYSTEM SET wal_level = logical;
ALTER SYSTEM SET max_replication_slots = 10;
ALTER SYSTEM SET max_wal_senders = 10;
-- Restart PostgreSQL after changing these settings
```

!!! note "excalibase-watcher handles slot and publication creation automatically"
    When `APP_CDC_CREATE_SLOT_IF_NOT_EXISTS=true` and `APP_CDC_CREATE_PUBLICATION_IF_NOT_EXISTS=true`, the watcher will create the replication slot and publication on first startup. No manual SQL setup is needed.

## Performance & Scalability

### Performance Characteristics

- **Low Latency**: Database change to WebSocket delivery in milliseconds
- **High Throughput**: Handles 1000+ concurrent subscriptions
- **Memory Efficient**: Uses Reactor Sinks with backpressure handling
- **Horizontally Scalable**: Every pod receives every event via NATS fan-out

### Horizontal Scaling

The watcher architecture solves the horizontal scaling problem:

| Concern | Old (embedded CDC) | New (watcher + NATS) |
|---------|-------------------|---------------------|
| **Replication slots** | One per pod (N slots for N pods) | One slot total (watcher owns it) |
| **Duplicate events** | Each pod processes every event | Each pod receives every event once via NATS |
| **Scaling** | Adding pods adds replication slots | Adding pods adds NATS consumers (lightweight) |
| **Resource usage** | Each pod holds a DB connection for CDC | Only watcher holds the DB connection |

### DDL Schema Auto-Refresh

When excalibase-watcher detects a DDL change (e.g., `ALTER TABLE`, `CREATE TABLE`), it publishes a DDL event on `cdc.{schema}._ddl`. The `NatsCDCService` receives this event and automatically:

1. Invalidates the schema reflector cache for that schema
2. Invalidates the full GraphQL schema cache
3. The next request rebuilds the GraphQL schema from the updated database

This means **schema changes no longer require an application restart**.

### Monitoring

**NATS Monitoring:**
```bash
# NATS server monitoring (port 8222)
curl http://localhost:8222/jsz?streams=true&consumers=true
```

**Application Metrics:**
- Active subscription count per table
- NATS consumer delivery/ack counts
- WebSocket connection count
- Error rates and types

## Production Deployment

### Security

**WebSocket Security:**
```yaml
# Use secure WebSocket in production
server:
  ssl:
    enabled: true
```

**Database Security:**
```sql
-- Create dedicated replication user for excalibase-watcher
CREATE USER cdc_user WITH REPLICATION;
GRANT SELECT ON ALL TABLES IN SCHEMA public TO cdc_user;
```

### High Availability

- **Watcher**: Deploy a single watcher instance per database (it owns the replication slot). Use Kubernetes restart policies or a standby for HA.
- **NATS**: Deploy a NATS cluster for high availability. JetStream provides persistence.
- **excalibase-graphql**: Deploy multiple pods behind a load balancer. Use sticky sessions or a WebSocket-aware load balancer.

**Client-side reconnection:**
```javascript
const client = createClient({
  url: 'ws://localhost:10000/{projectId}/graphql',
  retryAttempts: 5,
  retryWait: async function* () {
    for (const wait of [1000, 2000, 4000, 8000, 16000]) {
      yield wait;
    }
  }
});
```

### Troubleshooting

**Common Issues:**

1. **Subscription returns "Subscription execution failed"**
    - Check the GraphQL schema introspection: the subscription field is `<field>Changes`, and a field that names no table the role can select is refused

2. **No events received**
    - Verify `APP_NATS_ENABLED=true` on both watcher and excalibase-graphql
    - Check NATS stream has messages: `curl http://localhost:8222/jsz?streams=true`
    - Check watcher logs for CDC activity: `docker logs excalibase-watcher`

3. **Connection Refused**
    - Verify NATS is running and reachable
    - Check PostgreSQL logical replication is enabled (`SHOW wal_level;` should return `logical`)

**Debug Logging:**
```yaml
logger:
  levels:
    io.github.excalibase.cdc.NatsCDCService: DEBUG
    io.github.excalibase.config.ws.GraphQLWebSocketHandler: DEBUG
```

## Testing

### Unit Tests

Run the subscription-specific test suite:

```bash
# Test NatsCDCService (NATS consumer, routing, DDL cache invalidation)
mvn test -pl modules/excalibase-graphql-starter -Dtest=NatsCDCServiceTest

# Test the subscription service (event routing and delivery)
mvn test -pl modules/excalibase-graphql-starter -Dtest=SubscriptionServiceTest

# Test the WebSocket handler (needs Docker for the modules it builds on)
mvn test -pl modules/excalibase-graphql-api -am -Dtest=GraphQLWebSocketHandlerTest -Dsurefire.failIfNoSpecifiedTests=false
```

### Integration Testing

Test with a real database using Docker Compose:

```bash
# Start full environment (app + postgres + nats + watcher + observability)
make dev

# Connect to WebSocket for manual testing
wscat -c ws://localhost:10000/{projectId}/graphql -s graphql-transport-ws

# In another terminal, make database changes
make db-shell
INSERT INTO customer (first_name, last_name, email) VALUES ('Test', 'User', 'test@example.com');

# Verify events are received in WebSocket connection
```

## Limitations

### Current Limitations

- **Table-Level Granularity**: Subscriptions are per-table, not query-based
- **No Filtering**: Cannot filter subscription events by column values (all changes for a table are delivered)
- **Single Watcher**: One watcher instance per database (replication slot is single-consumer)

### Future Enhancements

- Cross-table subscription support
- Watcher health-check integration for cache TTL fallback

## Excalibase Ecosystem

| Project | Purpose | Links |
|---------|---------|-------|
| **excalibase-graphql** | Auto-generated GraphQL API | [GitHub](https://github.com/excalibase/excalibase-graphql) · [Docker Hub](https://hub.docker.com/r/excalibase/excalibase-graphql) |
| **excalibase-watcher** | Centralized CDC server (NATS publisher) | [GitHub](https://github.com/excalibase/excalibase-watcher) · [Docker Hub](https://hub.docker.com/r/excalibase/excalibase-watcher) |

## Summary

Real-time subscriptions in Excalibase GraphQL provide a robust, horizontally-scalable solution for streaming database changes to clients. By delegating CDC to [excalibase-watcher](https://github.com/excalibase/excalibase-watcher) and using NATS JetStream for event distribution, the architecture supports multiple pods without duplicate replication slots or events. DDL changes are automatically detected and trigger schema cache invalidation, eliminating the need for application restarts on schema changes.
