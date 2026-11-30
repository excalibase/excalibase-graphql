# MongoDB and DocumentDB

The engine serves a MongoDB or DocumentDB database through the same GraphQL endpoint and the same permission file as the
SQL databases. Set `APP_DATABASE_TYPE=mongodb` (or `documentdb`). The database type is the opt-in: nothing changes for
a deployment that does not set it.

Reads and writes (insert, update, delete by id) go through the same permission file as the SQL databases.

| | Served now | Not yet (later phases) |
|---|---|---|
| GraphQL | list, get by id, filters, ordering, paging, introspection, insert, update and delete by id | relationships, aggregates, subscriptions |
| Permissions | select, insert, update and delete per role from `permissions.yaml`: filters, checks, column lists, presets | `_not`, nested groups, relationships, `_exists`, per-role row limits |
| REST | refused | REST for documents |
| Console | not served | collection browser |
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

### How a rule becomes a filter

The engine never builds a MongoDB filter from request or document text. A rule becomes a typed predicate, the
permission filter is the first stage of every aggregation pipeline, and the request's own `where` is a later stage, so
it can narrow but not widen. Operators come from a closed list; `$where`, `$function` and `$expr` are never emitted, and
a value such as `"$where"` is only a value. SQL semantics are kept: a comparison against a missing or null field does not
match, and `_neq` does not return documents without the field.

A request without the session variable a filter needs is refused, and returns no rows.

## Known limits

- One project per engine. A MongoDB or DocumentDB engine refuses to start in multi-tenant mode (a provisioning URL), and
  answers `404 project_not_found` for any project but `APP_PROJECT_ID`. Per-project document databases are phase 4.
- A role sees only the collections it may read or insert into. A collection it holds no permission on is absent from its
  schema and from introspection, and asking for it answers an unknown-field error. A column a role may not read is removed
  from that role's schema and from its `where`, `orderBy` and types. A role with no collection at all sees one placeholder
  field, `_noReadableCollections`.
- Realtime and `graphql-ws` subscriptions answer `surface_not_served`.
- `/health` pings MongoDB: a wrong or unreachable URI reports the engine down. The start logs a warning instead of
  refusing, so an engine can start before its database does.
- The native-image build has not been tried with the MongoDB driver; use the JVM image.
- Reloading the permission document replaces the engine; a request in flight at that moment can fail once.
