# The rules file (format B)

The rules file says who may read and write which rows. It is a short file with one shape:
**table, then role, then action**. YAML and JSON are both read, and both give exactly the same
rules.

```yaml
posts:
  anon:
    select: { where: { published: true } }
  user:
    select: { where: { author_id: $user } }
    insert: { columns: [title, body, published], set: { author_id: $user } }
    update: { where: { author_id: $user }, columns: [title, body, published] }
    delete: { where: { author_id: $user } }
  admin:
    all: true
```

The same rules in JSON:

```json
{
  "posts": {
    "anon":  { "select": { "where": { "published": true } } },
    "user":  { "select": { "where": { "author_id": "$user" } },
               "insert": { "columns": ["title", "body", "published"], "set": { "author_id": "$user" } },
               "update": { "where": { "author_id": "$user" }, "columns": ["title", "body", "published"] },
               "delete": { "where": { "author_id": "$user" } } },
    "admin": { "all": true }
  }
}
```

The file holds rules and nothing else: no comments, no `format`, no `projectId`, no `jwt`. Token
settings live in the engine's own configuration (`APP_AUTH_*`).

The engine reads the file into the same permission model as the
[list format](permissions.md#3-permission-objects), so what is enforced does not change. The list
format keeps working. A file is read as the list format when its top level has any of the keys
`format`, `projectId`, `jwt`, `tables`, `functions` or `functionPermissions`; otherwise it is format B.

## Deny by default

A table, role or action the file does not mention does not exist for that role. Nothing is ever
read as "every row" by default. Roles that need everything on a table say so with `all: true`.

## Tables and roles

- A table is `name` (schema `public`) or `schema.name`, in lower case. Naming the same table
  twice (`posts` and `public.posts`) for the same role is refused.
- A role is a lower-case name such as `anon`, `user`, `editor`. `service` is never governed by the
  file and is refused here.

## Actions

| Action | Keys | Notes |
|--------|------|-------|
| `select` | `where` (required), `columns`, `limit`, `aggregations` | `columns` defaults to every column |
| `insert` | `columns` (required), `where`, `set` | `where` checks the new row; absent means any |
| `update` | `where` (required), `columns` (required), `check`, `set` | `check` is the rule the new row must pass |
| `delete` | `where` (required) | |
| `all` | `true` | every action, every row, every column; cannot be combined with another action |

- `true` in place of an object means every row and every column: `select: true`.
- `where: {}` means every row. It has to be written, so a forgotten `where` is an error rather
  than a rule that matches everything.
- `columns` is a list of names, or `"*"` for every column (including ones added later).
- `set` fills a column from a value or `$user`. A preset column is not settable by the client.
- `aggregations: true` exposes the aggregate fields (list format: `allowAggregations`).

## Conditions (`where`, `check`)

A condition is an object. Several keys are ANDed.

| Write | Means |
|-------|-------|
| `published: true` | `published` equals `true` |
| `author_id: $user` | `author_id` equals the signed-in user's id |
| `status: [open, closed]` | `status` is one of the list |
| `deleted_at: { _is_null: true }` | `deleted_at` is null (a bare `null`, `~` or blank value is refused) |
| `rank: { _gt: 3, _lt: 9 }` | operators: `_eq _neq _gt _gte _lt _lte _in _nin _like _nlike _is_null` |
| `_and: [..]`, `_or: [..]`, `_not: {..}` | logic |
| `author: { name: { _like: "a%" } }` | a related row matches (a foreign-key field) |
| `_exists: { _table: other, _where: {..} }` | a row exists in another table |
| `$user: { _eq: "u1" }` | compares the user id with a fixed value |

The expression grammar is the one in [Boolean expressions](permissions.md#4-boolean-expressions).

## `$user`

`$user` is the authenticated user's id: the token's `sub` (or the claim path the project's token
settings name). It is the only variable. No other claim, header or custom value can be
reached from this file; a rule that needs one (for example a second-factor level) uses the list
format. A value starting with `$` other than `$user`, and any `X-Excalibase-*` name, is an error.
A text value that must start with `$` or `_` is not expressible here.

## Errors

Anything the engine does not recognise refuses the whole file; nothing is applied partly. The
message names the place in the file and, where the text allows, the line and column:

```
posts.user.selct: unknown action "selct"; use select, insert, update, delete or all (line 4, column 5)
posts.user.select: needs a where (use where: {} for every row, or true instead of an object) (line 3, column 5)
posts.user.select.where: "a"._in takes an array or a session variable (line 2, column 3)
```

An unknown key, action, operator or variable, a misspelling, a `where` that is missing, or a role
the engine cannot govern are all errors. A typo cannot grant access.

YAML reads some unquoted values as numbers other than the digits written: `01234` as 668, `0x1F` as 31,
`1:20` as 80 and `1_000` as 1000. Such a value keeps that reading, and the file still loads, with a
`yaml_number` warning naming the line and the number it is read as. Quote the value (`"01234"`) to keep
the text as written.

## Checking a file

`excalibase validate <file>` reads it exactly as the engine does. Functions and function
permissions are not part of format B yet: use the list format for those.

## The console

The console reads and edits a rules file as it does the list format, and writes back in the file's own
format: YAML stays YAML (comments kept; if the console has to rewrite the whole text it is written as
YAML), JSON stays JSON. A file with no rules left is still a rules file. A rule it cannot show as tests
(`_not`, `_exists`, a related row, the `$user` key) is left as it is and stays editable in the YAML view.
A text value that starts with `$` cannot be written from the builder.

The file names no project, so the console learns it from the engine: `GET /_admin/v1/metadata` carries
`projectId` (the engine's `APP_PROJECT_ID`), and is left out when none is set. "Test as role", the Data
page and the API explorer use it; with none they say the project is not named. A role with `all: true`
shows in the access grid as everything, aggregations included.
