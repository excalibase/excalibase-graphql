# MongoDB and DocumentDB

The engine serves a MongoDB or DocumentDB database through the same GraphQL endpoint and the same permission file as the
SQL databases. Set `APP_DATABASE_TYPE=mongodb` (or `documentdb`). The database type is the opt-in: nothing changes for
a deployment that does not set it.

Reads and writes (insert, update, delete by id) go through the same permission file as the SQL databases.

| | Served now | Not yet (later phases) |
|---|---|---|
| GraphQL | list, get by id, filters, ordering, paging, introspection, insert, update and delete by id, `<collection>Changes` subscriptions on DocumentDB ([realtime](#realtime)) | relationships, aggregates, subscriptions on a real MongoDB server |
| Permissions | select, insert, update and delete per role from `permissions.yaml`: filters, checks, column lists, presets | `_not`, nested groups, relationships, `_exists`, per-role row limits |
| REST | list, filter, order, page, bulk insert, update and delete by id or by filter, OpenAPI description, under the same permissions ([REST](#rest)) | `rpc`, embedding, cursor paging |
| Console | schema page, data browser (browse, filter, add, edit, delete as service; read-only as a role), permissions page with the rule builder, REST and GraphQL explorer | "test as role" with an unsaved draft (answers `draft_unavailable`); relations on the schema page; `in` / `notIn` in the data browser filter; nested groups in the rule builder (it offers one flat group, as the engine enforces) |
| Roles | every role the document names (`anon` and unnamed roles see no collection); the `service` role bypasses the rules | |

## Start

```bash
APP_DATABASE_TYPE=mongodb
APP_PROJECT_ID=shop
APP_MONGODB_URI=mongodb://user:pass@mongo:27017/?authSource=admin
APP_MONGODB_DATABASE=shop
APP_MONGODB_COLLECTIONS_FILE=/etc/excalibase/collections.yaml
APP_SECURITY_JWT_ENABLED=true
METADATA_SOURCE=file
METADATA_FILE_PATH=/etc/excalibase/permissions.yaml
```

Use a DNS name for the host in `APP_MONGODB_URI`, not an IP address: the driver checks the TLS name of an IP host against reverse DNS, so a certificate that names the host can still be refused.

There is no open mode: without a permission document the engine refuses to start. A document that holds a rule the engine
cannot enforce exactly also refuses to start (and, on a reload, answers `503 permissions_unavailable` until it is fixed).

## Collections are declared

Documents have no schema, and sampling them would change the API whenever the data changed. Declare each collection:

```yaml
collections:
  - name: orders
    id: objectId          # objectId (default), string, int or long
    fields:
      owner: string
      status: string
      total: int           # string, objectId, int, long, double, boolean, datetime
      paid: boolean
      placedAt: datetime
```

The GraphQL field `id` is the document's `_id`. A stored value that is not the declared type is hidden, never guessed.

## Relations

> MongoDB favours embedding related data in one document, so prefer that. Declared relations are an opt-in
> convenience for references you would otherwise fetch twice, like Mongoose `populate`. There are no foreign keys:
> nothing checks that a referenced document still exists, and there are no cross-collection transactions.

A field that holds another collection's `_id`, or an array of them, can be followed as a nested field. Relations are
declared, never guessed from names such as `customerId`, the way SQL relations come from declared foreign keys:

```yaml
collections:
  - name: orders
    fields: {customerId: objectId, total: int}
    relations:
      customer: {to: users, field: customerId}                 # one document
      tags: {to: tags, field: tagIds, array: true}             # array of ids, kept in order
  - name: users
    fields: {name: string}
    relations:
      orders: {to: orders, mappedBy: customerId}               # the other side: documents that point here
```

```graphql
{ orders { total customer { name } tags { label } } }
```

```bash
curl '.../orders?select=total,customer(name),tags(label)'
```

- A reference to a document that does not exist (or that the caller may not read) is `null`; a missing member of an array
  or a list is left out. The target collection's row and column rules apply to every hop, exactly as if it were read at the
  root. A relation is absent from the schema when its target is unreadable, or when the column that holds the ids is
  hidden or masked for the caller.
- One query per relation level, however many documents the level has: the ids of all parents go to the target in one
  `$in`. A `mappedBy` list shows at most `maxRows` documents per parent, ordered by id, counted inside each parent (databases without window functions get one capped query per parent).
- Relations may be followed `maxRelationDepth` times in one request (0 to 5, default 2; 0 turns them off); more is refused. A column list that leaves out an array of ids hides the relation it feeds. Arrays of ids
  are read-only: they are not a declared field, so a write cannot set them.

## Permissions

The same file as the SQL engines. A table is named `<database>.<collection>`, with the database set in
`APP_MONGODB_DATABASE`:

```yaml
format: 1
projectId: shop
tables:
  - table: shop.orders
    role: user
    select:
      filter: {"owner": {"_eq": "X-Excalibase-User-Id"}}
      columns: ["id", "owner", "status", "total"]
```

What is accepted: a comparison, or one flat `_and` or `_or` of comparisons, on a declared field. Operators `_eq _neq
_gt _gte _lt _lte _in _nin _like _nlike _is_null`. Values are literals of the field's declared type, or a session
variable (`X-Excalibase-*`) for every operator except `_in` and `_nin`. A column list must include `id`; fields left out
are removed from that role's schema. A collection no role may select is in no role's schema.

Refused when the document loads, never ignored: `_not`, a nested `_and`/`_or`, relationship filters, `_exists`,
session-variable checks, a per-role row `limit`, a literal of the wrong type, a literal written as a claim (`{{...}}`),
an `_in` literal holding a comma, and a table or column that is not declared. The same applies to the filters and checks
of insert, update and delete.

### Writes

```yaml
  - table: shop.orders
    role: user
    select:
      filter: {"owner": {"_eq": "X-Excalibase-User-Id"}}
      columns: "*"
    insert:
      check: {}
      columns: ["status", "total"]
      set: {"owner": "X-Excalibase-User-Id"}
    update:
      filter: {"owner": {"_eq": "X-Excalibase-User-Id"}}
      check: {"status": {"_neq": "shipped"}}
      columns: ["status", "total"]
    delete:
      filter: {"owner": {"_eq": "X-Excalibase-User-Id"}}
```

A role gets a mutation only for the operations it holds: `createOrders(input:)`, `updateOrders(id:, input:)` and
`deleteOrders(id:)`. Each works on one document, chosen by id.

- **Insert**: the engine fills the `set` presets, then judges the new document against `check` before it stores it. A
  preset field cannot be sent by the client. A role that may insert but not read gets `{ affected_rows }` back.
- **Update**: the document must pass the update `filter` and the role's select filter (a role never changes a document it
  cannot read), and the document it would become must pass `check`. Only the listed `columns` can be set; the id cannot.
  A document the filter does not reach answers `null`, never an error that would tell the caller it exists.
- **Delete**: the delete `filter` and the select filter. The removed document is returned, shaped as the role reads it.
- A failed check answers `extensions.code = permission_check_failed` and writes nothing.
- A write is one statement, because a standalone MongoDB has no transaction to roll back. An update writes only if every
  declared field is still as it was read, so a concurrent change answers "try again" instead of being overwritten on a stale
  check.
- Update and delete need the role to hold select too; without it the mutations are not in its schema.
- Writes need the `permissions` document. Hand-written rls-core policies (library use) grant no writes.

### Service role

A token minted from a secret API key (role and scope both `service`) is not judged by the rules: it reads and writes every
declared field of every declared collection, with no row filter, check or preset. It still reaches nothing the collections
file does not declare, and the field values pass the same type checks. A service token that picks another role with
`X-Excalibase-Role` is judged as that role.

## REST

The same collections are served over PostgREST-style REST at `/{projectId}/api/v1/{collection}`. A REST call is turned
into the GraphQL request the engine already answers, with every value sent as a variable, so a REST caller meets exactly
the row filter, check, column list, presets and per-role schema a GraphQL caller meets. The `service` role (a signed
`scope=service` token) bypasses the rules on declared collections and fields and nothing else.

```bash
# list, filtered, ordered, paged
curl "$HOST/shop/api/v1/orders?status=eq.open&total=gte.10&order=total.desc&limit=20&offset=0&select=id,owner,total" \
  -H "Authorization: Bearer $TOKEN"

# create (the role's presets fill the rest; the document comes back with return=representation)
curl -X POST "$HOST/shop/api/v1/orders" -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -H "Prefer: return=representation" -d '{"status":"new","total":5}'

# create many (an array of up to 1000 documents)
curl -X POST "$HOST/shop/api/v1/orders" -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '[{"status":"new","total":5},{"status":"new","total":6}]'

# change or remove every document a filter matches (a filter is required)
curl -X PATCH  "$HOST/shop/api/v1/orders?status=eq.open&total=lt.10" -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" -d '{"status":"closed"}'
curl -X DELETE "$HOST/shop/api/v1/orders?status=eq.closed" -H "Authorization: Bearer $TOKEN"

# the OpenAPI description of what this role may reach
curl "$HOST/shop/api/v1" -H "Authorization: Bearer $TOKEN" -H "Accept: application/openapi+json"

# change or remove ONE document, by id
curl -X PATCH  "$HOST/shop/api/v1/orders?id=eq.65f0c0ffee0000000000a001" -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" -d '{"status":"closed"}'
curl -X DELETE "$HOST/shop/api/v1/orders?id=eq.65f0c0ffee0000000000a001" -H "Authorization: Bearer $TOKEN"
```

### Filters

`column=operator.value`, several filters are ANDed. The operators a field type has come from the engine's capabilities,
the same list GraphQL offers:

| Operator | REST | String, int, long, double, datetime | Boolean, id (`objectId`) |
|---|---|---|---|
| equal, not equal | `eq`, `neq` | yes | yes |
| order | `gt`, `gte`, `lt`, `lte` | yes | refused |
| member | `in.(a,b,c)` (quote a value holding a comma: `in.("a,b",c)`) | yes | yes |
| null test | `is.null`, `not.is.null` | yes | yes |

An operator the field type does not have answers `400` naming the operator and the field, for example
`Operator "gt" is not supported on BOOLEAN field "paid"`. Refused with `400`, never ignored: `like`, `ilike`, `match`,
`cs`, `fts` and every other PostgREST operator, `not.` on anything but `is.null`, the `or`, `and` and `not` groups, a
repeated operator on one column, a value of the wrong type (`total=eq.abc`), and a column the role cannot see (it is
reported as unknown, the same as a column that does not exist). A filter can narrow what the role may read, never widen it.

`select=a,b` (or `*`) chooses fields, `order=col.asc,col2.desc` sorts, `limit` and `offset` page (a `limit` above
`app.max-rows` is a `400`). Embedding (`select=owner(id)`), `Range` paging, cursors, CSV and the singular-object media
type are not served.

### Writes

- `POST` takes one JSON object, or an array of them (a bulk insert). The body may carry only the columns the role may
  set; a preset (`set:` in the file) is filled by the engine and cannot be sent. The answer is `201`, with the stored
  documents as a list when the request has `Prefer: return=representation` and the role may read them, and no body
  otherwise. A bulk insert holds 1 to 1000 documents (`Empty bulk insert` and `Bulk insert exceeds maximum of 1000` are
  `400`) and every document is checked before the first is stored, so one bad document stores none. The insert itself is not a transaction: an id taken by a racing write, or a driver failure, in the middle of the batch can leave the earlier documents stored. A repeated or
  already-taken `id` is refused. With `return=representation` a bulk insert may hold at most `app.max-rows` documents.
- `PATCH` (and `PUT`, which is the same) and `DELETE` with `id=eq.<id>` and no other parameter change or remove ONE
  document. A document the role's filter does not reach is `404`, the same as one that does not exist. The answer is `200`
  with the document as a one-element list under `return=representation`, and `204` otherwise.
- `PATCH` and `DELETE` with any other filter change or remove every document the role's own filter and the request's
  filters both reach, as in the SQL dialects. With no filter the answer is `400` `At least one filter is required`;
  `select`, `order`, `limit` and `offset` mean nothing to a write and are refused. A call reaches at most 1000 documents
  (`app.max-rows` under `return=representation`); more is `400` and nothing changes. The role's `check` is judged on every
  document before the first is written, so one failing document is `403 permission_check_failed` and none changes. No
  match is not an error: `204`, or `200` with an empty list under `return=representation`.
- A document that fails the role's `check` is `403 permission_check_failed` and nothing is written.
- A standalone MongoDB has no multi-document transaction. A document changed by someone else while a filter write runs
  stops it (`400`, try again), and the documents before it keep their change.

### OpenAPI

`GET /{projectId}/api/v1` with `Accept: application/openapi+json` answers an OpenAPI 3.0.3 document built from the same
view of the permissions as the data. A collection the role can neither read nor write is absent; each path holds only the
methods the role has; a schema names only the fields the role may see (the fields it may set, for a role that can insert
but not read). Filter parameters, the bulk body and the row caps are described.

### Status codes

| Status | Meaning |
|---|---|
| `400` `bad_request` | a column, operator, value or body the surface refuses, with the reason |
| `403` `permission_denied` | the role can see the collection but holds no permission for this operation |
| `403` `permission_check_failed` | the written document fails the role's `check` |
| `404` `not_found` | no such collection or document, or the role has no permission on the collection at all (a hidden collection is indistinguishable from a missing one) |
| `501` `surface_not_served` | `rpc` |
| `503` `permissions_unavailable` | the permission document cannot be enforced |

### How a rule becomes a filter

The engine never builds a MongoDB filter from request or document text. A rule becomes a typed predicate, the
permission filter is the first stage of every aggregation pipeline, and the request's own `where` is a later stage, so
it can narrow but not widen. Operators come from a closed list; `$where`, `$function` and `$expr` are never emitted, and
a value such as `"$where"` is only a value. SQL semantics are kept: a comparison against a missing or null field does not
match, and `_neq` does not return documents without the field.

A request without the session variable a filter needs is refused, and returns no rows.

## Realtime

On DocumentDB, `<collection>Changes` (GraphQL over `graphql-transport-ws`) and `/api/v1/realtime` deliver inserts,
updates and deletes, each image judged by the role's select rule and cut to its columns, exactly as a read would return
the document. The watcher reads them from DocumentDB's data tables and publishes them over NATS, as for PostgreSQL. The
semantics, the cases never delivered and the setup are in [Subscriptions](../features/subscriptions.md#documentdb).

- The database name must not be a reserved schema name (`auth`, `excalibase`, `excalibase_meta`, or one in
  `app.reserved-schemas`): the engine refuses to start with one.
- Realtime is served with `app.database-type=documentdb` only. A real MongoDB server (`mongodb`) has no change source
  here, so its subscriptions are refused with `surface_not_served`.

## Known limits

- `APP_DATABASE_TYPE=mongodb` (or `documentdb`) serves one project: it refuses to start beside a provisioning URL, and
  answers `404 project_not_found` for any project but `APP_PROJECT_ID`. A multi-tenant engine serves document projects
  by their own vault record instead: see [Multi-tenant](#multi-tenant).
- A role sees only the collections it may read or insert into. A collection it holds no permission on is absent from its
  schema and from introspection, and asking for it answers an unknown-field error. A column a role may not read is removed
  from that role's schema and from its `where`, `orderBy` and types. A role with no collection at all sees one placeholder
  field, `_noReadableCollections`.
- Realtime needs DocumentDB, the watcher's `documentdb` mode and the platform's setup ([realtime](#realtime)).
- `/health` pings MongoDB: a wrong or unreachable URI reports the engine down. The start logs a warning instead of
  refusing, so an engine can start before its database does.
- The native-image build has not been tried with the MongoDB driver; use the JVM image.
- Reloading the permission document replaces the engine; a request in flight at that moment can fail once.

## Multi-tenant

A multi-tenant engine (one with `app.security.multi-tenant.provisioning-url`) serves each project from the database its
own vault record names. A project whose record says `engine: mongodb` or `engine: documentdb` is answered by a document
engine of its own; every other project stays SQL, on the same engine and the same ports. Leave `APP_DATABASE_TYPE` unset:
the document type there means one project, and is refused beside a provisioning URL.

**Nothing in the platform files a document record yet.** Until the control plane writes one (the gateway address, an
engine login, the CA and the collections), a DocumentDB project is still served as the Postgres record it has today.

### The vault record

```json
{"engine": "documentdb", "host": "app-gateway.ns.svc.cluster.local", "port": "10260", "database": "app",
 "username": "engine", "password": "...", "tls": "required", "sslrootcert": "-----BEGIN CERTIFICATE-----...",
 "collections": [{"name": "orders", "fields": {"owner": "string"}}]}
```

- `engine` is `mongodb` or `documentdb`. A build without the document plugin refuses the project.
- `tls: required` and a CA in `sslrootcert` are always required: the server is checked against that CA alone, and its
  certificate must name `host`, whatever `app.tenant-db.sslmode` says.
- `host` must be a DNS name (the gateway's service name), never an IP address in any form: such a record is refused.
- `collections` is required and non-empty, in the shape of the collections file (as a list, or as text holding one).
- Each project gets its own engine, keyed by its exact id, built only from its own record and its own permission
  document: the login goes to the driver as a credential (never inside a URI), over TLS with host-name checking, with a
  pool of 4 connections and the record's database as the auth source. A changed record or permission version builds a
  new engine; the old one closes after a grace period, or at once when the project is suspended.
- Host and database are checked as for SQL records. A record that carries `permissions`, `policies`, `columnPolicies`,
  `openCollections` or `uri` is refused: rules come only from the project's permission document.
- The login should be one per project with `readWrite` on its own database only. The engine reaches only the record's
  database, but isolation must not rest on that field alone.

### How a request is served

- The project is the first path segment, checked by the engine before anything runs (`404` for one the vault does not
  know, `503 project_paused` for a paused one). The authentication filter reads the project's record once and the
  request is served as SQL or as documents from that one record, so a record that changes mid-request cannot move it to
  the other path.
- Each project gets its own engine, keyed by its exact id (no case folding, no trimming, no decoding), built only from its
  own record and its own permission document. The login goes to the driver as a credential, never inside a URI, over TLS
  with host-name checking, with a pool of 4 connections and the record's database as the auth source.
- GraphQL and REST (and the OpenAPI document) are served from the same engine and the same permissions, as for a
  single-project engine.
- A changed record (a rotated password) or a new permission version builds a new engine; the old one closes after a grace
  period, so requests running on it finish. A suspension closes it at once.
- Realtime, testing a draft, functions (`/rpc`) and every other SQL surface answer `501 surface_not_served`, naming the
  project's engine.

### Status codes

| Status | Code | When |
| --- | --- | --- |
| `404` | `project_not_found` | The vault does not know the project, or it was suspended. |
| `501` | `surface_not_served` | A surface documents do not have: realtime, drafts, functions. |
| `503` | `project_paused` | The project is paused. |
| `503` | `permissions_unavailable` | Its permission document cannot be read, or no permission source is configured. |
| `503` | `project_unavailable` | Its engine cannot be built, or its database is out of reach (down, refusing the login). |

Every refusal is a fixed body: none names a host, a port, a login or another project.
