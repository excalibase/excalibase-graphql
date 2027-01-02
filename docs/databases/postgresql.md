# PostgreSQL

PostgreSQL runs every operator and feature the engine knows. Its schema is pinned by a snapshot test: building the
filter inputs from the dialect's declaration changes nothing a PostgreSQL client sees.

## Filter operators by column type

| Column | Operators |
|---|---|
| text | `eq` `neq` `like` `ilike` `contains` `startsWith` `endsWith` `regex` `iregex` `in` `notIn` `isNull` `isNotNull` |
| `tsvector` | `search` `webSearch` `phraseSearch` `rawSearch` |
| integer, float, date and time | `eq` `neq` `gt` `gte` `lt` `lte` `in` `notIn` `isNull` `isNotNull` |
| boolean | `eq` `neq` `isNull` `isNotNull` |
| `json`, `jsonb` | `eq` `neq` `contains` `containedBy` `hasKey` `hasKeys` `hasAnyKeys` `isNull` `isNotNull` |
| array | `eq` `neq` `contains` `containedBy` `overlaps` `arrayContains` `arrayHasAny` `arrayHasAll` `isNull` `isNotNull` |
| enum | `eq` `neq` `in` `notIn` `isNull` `isNotNull` |

REST: `eq neq gt gte lt lte like ilike match imatch in notin is isdistinct isnotnull cs cd ov sl sr nxl nxr adj fts
plfts phfts wfts haskey jsoncontains contains jsoncontained containedin jsonpath jsonpathexists arraycontains
arrayhasany arrayhasall arraylength startswith endswith vector`.

## Features

All of: aggregates, upsert (`onConflict`), nested inserts, `distinctOn`, vector search, tracked functions,
subscriptions, arrays and composite types. See the [matrix](../database-compatibility.md#features).

A write runs as one statement with `RETURNING`; see [several writes in one mutation](../graphql/index.md#several-writes-in-one-mutation).

## Foreign tables

On a self-hosted database, updates and deletes on a foreign table (`postgres_fdw`) never reach a row outside their
filter. When Postgres can send the whole filter to the other server, the write runs there as written; plain
comparisons on plain columns are sent. When it cannot (for example a filter on an enum column, a text search or a
permission rule over another table), Postgres writes the rows one by one by their place, and the engine looks up each
place first. A table that is one plain table on the other side takes such a write. Where two rows share a place, as in
a partitioned table, the write is refused with `400` and nothing is written: filter by plain columns, or write on the
other server.

In a database with a foreign server, every update and delete first asks Postgres how it will run, two short questions in
the same transaction, so a foreign partition attached later counts at once. The first foreign server itself counts
once the engine has read the schema again: a few seconds, or after a restart where the
[check for schema changes](../deploy/standalone.md#schema-changes) is off. A database without one is asked nothing.

A view over a foreign table takes a write whose filter can be sent. Otherwise every place of the far table is read
first, and the write is refused when a place holds two rows, or when more than one user mapping could apply.

The engine's database user needs every right a write uses. A write by place needs `SELECT` on the whole foreign table,
not only on some of its columns, and `USAGE` on its schema; a write that lacks it is refused and nothing is written.
