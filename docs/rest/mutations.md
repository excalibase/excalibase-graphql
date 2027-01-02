# REST — Mutations

Writes go through `POST` (insert), `PATCH` (partial update), `PUT` (replace),
and `DELETE`. Every write uses the `Content-Profile: <schema>` header for
multi-schema routing (reads use `Accept-Profile`).

For the GraphQL equivalent of every mutation below, see
[GraphQL overview](../graphql/index.md#mutations).

## Insert — POST

```bash
curl -X POST https://api.example.com/api/v1/issues \
  -H "Authorization: Bearer $JWT" \
  -H "Content-Type: application/json" \
  -H "Content-Profile: kanban" \
  -H "Prefer: return=representation" \
  -d '{"title": "New issue", "status": "todo", "priority": "high"}'
```

Returns `201` with the created row (see [Response shape](#response-shape)):

```json
{ "data": { "id": 42, "title": "New issue", "status": "todo", "priority": "high", "created_at": "2026-04-16T01:00:00+00:00" } }
```

**Bulk insert** — send an array:

```bash
curl -X POST https://api.example.com/api/v1/issues \
  -H "Content-Profile: kanban" \
  -H "Content-Type: application/json" \
  -d '[
    { "title": "First",  "status": "todo" },
    { "title": "Second", "status": "todo" }
  ]'
```

**Upsert on conflict** — use the `Prefer: resolution=merge-duplicates` header:

```bash
curl -X POST https://api.example.com/api/v1/issue_labels \
  -H "Content-Profile: kanban" \
  -H "Content-Type: application/json" \
  -H "Prefer: resolution=merge-duplicates" \
  -d '{"issue_id": 1, "label_id": 5}'
```

Without the header, a conflict returns `409 Conflict`. The upsert merges on the primary key; name another unique
key with `on_conflict` (comma-separated columns):

```bash
curl -X POST "https://api.example.com/api/v1/products?on_conflict=sku" \
  -H "Prefer: resolution=merge-duplicates" \
  -d '{"sku": "E-5", "name": "Cola Zero"}'
```

**Ignore duplicates** — `Prefer: resolution=ignore-duplicates` inserts the rows whose key is new and leaves the
rest as they are (`ON CONFLICT DO NOTHING`). With `return=representation` only the rows actually inserted come back.
It targets the primary key, or the columns named by `on_conflict`, so a clash on any other unique key is still a
`409`. A table with no primary key needs `on_conflict` on MySQL (`400` otherwise).

**Bulk resolution** — both preferences work on an array. `merge-duplicates` updates the rows that exist and inserts
the rest in one transaction, answering every row written; a row that fails rolls the whole request back.
`Preference-Applied` lists the resolution that was honoured. Sending both resolutions, merging on a table with no
primary key and no `on_conflict`, or naming the same key twice in one merge is a `400`.

**All objects in an array must have the same keys.** An array whose objects differ gets `400 All object keys must
match` (as PostgREST does). Earlier versions filled a missing key with `NULL`, which on a merge would have wiped the
existing value, so this is a breaking change for clients that sent ragged arrays: send every key in every object. An
array of anything but objects is also a `400`. The PostgREST `columns=` parameter is not supported.

**Dry run** — `Prefer: tx=rollback` executes the statement and returns the
result but rolls back the transaction. Useful for testing write paths:

```bash
curl -X POST https://api.example.com/api/v1/issues \
  -H "Prefer: tx=rollback" \
  -d '{"title": "will not persist"}'
```

## Update — PATCH

Update rows matching a filter. Same filter syntax as reads.

```bash
curl -X PATCH "https://api.example.com/api/v1/issues?id=eq.42" \
  -H "Content-Profile: kanban" \
  -H "Content-Type: application/json" \
  -d '{"status": "in_progress"}'
```

Bulk update via a broader filter:

```bash
curl -X PATCH "https://api.example.com/api/v1/issues?project_id=eq.1&status=eq.todo" \
  -H "Content-Profile: kanban" \
  -d '{"priority": "medium"}'
```

## Replace — PUT

Replace the full row (all non-PK columns are required in the body).

```bash
curl -X PUT "https://api.example.com/api/v1/issues?id=eq.42" \
  -H "Content-Profile: kanban" \
  -H "Content-Type: application/json" \
  -d '{"title": "Updated", "status": "done", "priority": "low", "project_id": 1, "story_points": 3}'
```

## Delete — DELETE

```bash
curl -X DELETE "https://api.example.com/api/v1/issues?id=eq.42" \
  -H "Authorization: Bearer $JWT" \
  -H "Content-Profile: kanban"
```

Bulk delete with a broader filter:

```bash
curl -X DELETE "https://api.example.com/api/v1/issues?status=eq.done&created_at=lt.2024-01-01" \
  -H "Content-Profile: kanban"
```

## Deleting a row other rows point to

The foreign key's `ON DELETE` rule decides, in the database, for REST and GraphQL alike:

| Rule | What happens |
|---|---|
| `CASCADE` | The linked rows are deleted too, at every level |
| `SET NULL`, `SET DEFAULT` (Postgres) | The linked rows stay and their key is changed |
| `RESTRICT`, `NO ACTION` (the default) | The delete is refused with `foreign_key_violation`; a bulk delete, or a GraphQL mutation with several fields, changes nothing |

The answer lists only the rows the request's own filter matched, and `Prefer: max-affected` counts only those.

**Permissions do not limit the rule.** A role's `delete` permission chooses which rows its request may delete. A
cascade or `SET NULL` then reaches linked rows the role can neither read nor delete, and Postgres row level security
does not stop it either. A refusal tells the role that a linked row exists. Choose the foreign key's rule with that in
mind.

## Response shape

A write answers `{"data": ...}` when representation is requested
(`Prefer: return=representation`): a single-object `POST` answers the row as an
object, while an array `POST`, `PATCH`, `PUT` and `DELETE` answer an array of rows.
This is kept as it is for existing clients; send a one-element array to always get an
array back. A row the role may not read is not represented. A tracked function that
returns a single row answers `{"data": {...}}`, or `{"data": null}` when it returns no
row; a set-returning one answers `{"data": [...]}`.

## Returning a representation

By default write responses include the affected row(s). To get full
Postgres-style representation control, use the `Prefer: return=*` headers:

| Header | Effect |
|---|---|
| `Prefer: return=representation` | Return the full row (default) |
| `Prefer: return=minimal` | Return `204 No Content` with no body — faster for bulk writes |
| `Prefer: return=headers-only` | Return only the `Location` header pointing at the new row |

```bash
curl -X POST https://api.example.com/api/v1/issues \
  -H "Prefer: return=minimal" \
  -H "Content-Profile: kanban" \
  -d '[{"title":"a"},{"title":"b"},{"title":"c"}]'
# HTTP/1.1 204 No Content
```

## Transaction control

| Header | Effect |
|---|---|
| `Prefer: tx=commit` | Default — commit the statement |
| `Prefer: tx=rollback` | Execute and return result but roll back the transaction (dry-run writes) |

`Prefer` is read as RFC 7240 describes it: from every `Prefer` line, with names in any case (values as written), and
the first of a repeated `return` or `count` counts. Either `resolution` is honoured wherever it stands, and asking for
both is refused. Two are stricter, so that a write meant to be held back is not saved:

- `tx=rollback` wins over `tx=commit` wherever it stands, and the lowest `max-affected` counts.
- A write is refused with `400` when `tx` is neither `commit` nor `rollback`, when `max-affected` has no number, when
  `tx` or `max-affected` follows a `;` or a missing comma or is wrapped in quotes, or when a quoted value is not
  closed.

`tx=rollback` also applies to function calls. `max-affected` caps `PATCH`, `PUT`, `DELETE` and `POST`; a function
call that asks for it is refused. The cap counts every row the write changes, those the role cannot read back
included. A `POST` is judged on the rows it sends, before anything is written, so rows that
`resolution=ignore-duplicates` would skip, or that an upsert would leave as they are, still count. A document database
refuses both.

On MySQL, a trial, or a `PATCH`, `PUT` or `DELETE` with `max-affected`, on a table whose engine has no
transactions (such as MyISAM or MEMORY) is refused with `400` before anything is written
([tables without transactions](../databases/mysql.md#tables-without-transactions)). A trial of a function call cannot
undo what the function writes to such a table, and no database undoes what a function does outside the transaction (a
Postgres sequence still advances).

GraphQL cannot hold a mutation back: a mutation sent with `tx=rollback` or `max-affected`, or with either written so
that it cannot be read, is refused with `400` and nothing runs. Send it without them. A query is answered as always.

Nested transactions / multi-statement transactions are NOT supported via a
single REST call. Use GraphQL mutations (which compose in one document) or
a tracked `VOLATILE` function if you need atomicity across multiple writes.

## Functions

Tracked functions are called at `GET`/`POST /rpc/<fn>`; procedures are not exposed.
See [Functions](../features/functions.md).

## Error responses

| Status | `code` | Meaning |
|---|---|---|
| `400` | `foreign_key_violation` | The referenced row does not exist, or a referencing row still does (`constraint` names the key) |
| `400` | `check_violation` | A `CHECK` constraint failed (`constraint` names it) |
| `400` | `not_null_violation` | A required column has no value (`column` names it) |
| `400` | `exclusion_violation` | An `EXCLUDE` constraint failed (`constraint` names it) |
| `400` | `raised_exception` | A trigger or function raised an error (Postgres `RAISE EXCEPTION`, MySQL `SIGNAL`); `message` is the raised message only |
| `400` | `invalid_value` | A value the column's type cannot hold, in a filter or the body (`column` names it when known) |
| `400` | — | Malformed filter, unknown column or operator, invalid JSON body (`error` says which) |
| `401` | — | Missing/invalid JWT |
| `403` | `permission_denied` | A method the role holds no permission for, or a column it may not write (`column` names it); a column the permission presets says it is set by the server |
| `403` | `permission_check_failed` | A written row does not pass the role's permission `check` |
| `404` | — | Missing `Accept-Profile` / `Content-Profile` header in multi-schema mode, or unknown table |
| `409` | `unique_violation` | Primary key or unique constraint violation without `Prefer: resolution=merge-duplicates` (`constraint` names it) |
| `500` | `commit_unknown` | The connection was lost while committing: the write may or may not have been applied. Do not retry blindly; read the data first |
| `503` | `project_unavailable` | The project's database cannot be reached (down, restarting, or a pause not yet reported). Nothing was written: retry later |
| `503` | `project_paused` | The project is paused. Retry later, after it is resumed |
| `500` | `internal_error` | A fault on the server's side; the body says nothing more and the cause is logged |

Errors return a JSON body with a stable `code`, a `message`, the same text in
`error` for older clients, and the `constraint` or `column` it is about when
known:

```json
{
  "code": "unique_violation",
  "message": "duplicate key value violates unique constraint \"issues_pkey\"",
  "error": "duplicate key value violates unique constraint \"issues_pkey\"",
  "constraint": "issues_pkey"
}
```

The message is the database's primary message only: never the PL/pgSQL context
(`Where: PL/pgSQL function … line N`), the `Detail` line with row values, the
SQL text or a stack trace.

A write whose rows fail the role's permission `check` (`403`) is typed and rolls
back whole; a method the role holds no permission for on a table it can see is
`403 permission_denied`. The message never contains database text; `error`
mirrors `message` for older clients:

```json
{
  "code": "permission_check_failed",
  "message": "A written row does not pass the role's permission check",
  "error": "A written row does not pass the role's permission check"
}
```

See the [error contract](../features/rls-architecture.md#error-contract).
