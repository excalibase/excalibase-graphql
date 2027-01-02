# REST — Pagination

Two complementary pagination models:

1. **Offset-based** — `?limit=N&offset=M`. Simple, allows random access, good
   for small-to-medium result sets.
2. **Range-based** — `Range: 0-9` header. PostgREST-compatible, no URL changes
   between pages.

Both return `Content-Range` headers so the client knows the total row count
(when `Prefer: count=exact` is set).

## Offset-based

```bash
GET /api/v1/issues?limit=10&offset=0
GET /api/v1/issues?limit=10&offset=10
GET /api/v1/issues?limit=10&offset=20
```

Response:

```json
{
  "data": [ ... 10 rows ... ],
  "pagination": { "limit": 10, "offset": 0, "total": null }
}
```

The `total` field is `null` unless the request includes the count header
(see below). Compute `hasNextPage` client-side: `offset + data.length < total`.

## Range header

```bash
GET /api/v1/issues -H "Range: 0-9"    # first 10 rows
GET /api/v1/issues -H "Range: 10-19"  # next 10
```

Response:

```
HTTP/1.1 206 Partial Content
Content-Range: 0-9/15
```

Body is the same envelope as offset queries. The `Content-Range` header is
always set on `Range`-based requests. For offset/limit-based requests you
must opt in with `Prefer: count=exact`.

## Total row count — `Prefer: count=exact`

```bash
curl "https://api.example.com/api/v1/issues?limit=10&offset=0" \
  -H "Accept-Profile: kanban" \
  -H "Prefer: count=exact"
```

Returns:

```
HTTP/1.1 200 OK
Content-Range: 0-9/342
Preference-Applied: count=exact
```

```json
{
  "data": [ ... 10 rows ... ],
  "pagination": { "limit": 10, "offset": 0, "total": 342 }
}
```

**When to use:**

- `Prefer: count=exact` runs a `COUNT(*)` on the filter — accurate but slow
  on large tables with complex WHERE clauses.
- Default (no header) skips the count entirely — fastest, client has no
  total and can only check `hasNextPage` by fetching one extra row.

## Ordering for stable pagination

Always pair `limit` / `offset` with an explicit `order` — Postgres row order
is non-deterministic without one, so subsequent pages may overlap or skip
rows:

```bash
GET /api/v1/issues?limit=10&offset=0&order=id.asc
```

For infinite-scroll / forward-only pagination, prefer **cursor pagination**
(simulate with a `gt`-based filter on a sortable column):

```bash
# Page 1
GET /api/v1/issues?limit=10&order=id.asc

# Page 2 — fetch rows after the last id from page 1
GET /api/v1/issues?limit=10&order=id.asc&id=gt.10

# Page 3
GET /api/v1/issues?limit=10&order=id.asc&id=gt.20
```

Filtering on the key like this (`id=gt.`) is O(1) per page regardless of table
size — no `OFFSET` scan. Use it for large tables. The `endCursor` paging below
is not always as cheap: on PostgreSQL an upward `order` by a column other than
the key can read more of the index the deeper the page is.

For strict Relay-style cursor pagination with `edges { node, cursor }`
shapes, use the GraphQL `<Table>Connection` field instead.

## Cursor pagination — `first` and `after`

On PostgreSQL and MySQL, `first=N` answers a page of at most `N` rows (never
more than `app.max-rows`) with a `pageInfo` object. Pass `pageInfo.endCursor`
back as `after` to read the next page:

```bash
GET /api/v1/issues?first=20&order=priority.desc
GET /api/v1/issues?first=20&order=priority.desc&after=<pageInfo.endCursor>
```

```json
{
  "data": [ ... 20 rows ... ],
  "pageInfo": { "hasNextPage": true, "endCursor": "ck2.eyJvIjoi..." }
}
```

- The rows are ordered by `order`, then by the primary key, so rows that share
  a value come in key order and every row is answered once, in both
  directions, with several order columns and with empty values. Without
  `order`, rows come in key order.
- Send the same `order` with every page. A cursor made for another `order` is
  refused with `400`; start again without `after`.
- On MySQL a page with a cursor is ordered by a `SET` column's member bits,
  the first member lowest.

Where no exact position can be kept, the page is still answered, with
`"endCursor": null` and the reason in `pageInfo.cursorRefused`; a cursor sent
for such an order is refused with `400` and the same sentence:

| `cursorRefused` | When |
|---|---|
| `Rows cannot be paged by this column's type; page with limit and offset.` | SQLite; a MySQL `JSON` or spatial column; a Postgres composite type; a vector search; a page whose last row holds a zero date |
| `This value is too long to page by; page with limit and offset.` | the cursor would be longer than 6000 characters; a MySQL text value longer than `max_sort_length` sorts, in a collation other than the `_0900_` ones |
| `This table has no key you can read; page with limit and offset.` | a view, a table without a primary key, or a caller who cannot read every key column |

An `after` that is not a cursor is a plain value of the first `order` column,
as before: rows with a value greater than it. MongoDB and DocumentDB projects
page with `limit` and `offset`.

## Worked example

Fetch the first 20 high-priority open issues in a kanban project, with
total count for UI pagination:

```bash
curl "https://api.example.com/api/v1/issues\
?select=id,title,status,priority\
&project_id=eq.1\
&status=in.(todo,in_progress)\
&priority=eq.high\
&order=created_at.desc\
&limit=20&offset=0" \
  -H "Authorization: Bearer $JWT" \
  -H "Accept-Profile: kanban" \
  -H "Prefer: count=exact"
```

```json
{
  "data": [ ... 20 rows ... ],
  "pagination": { "limit": 20, "offset": 0, "total": 87 }
}
```

Client logic:

```ts
const pageSize = 20;
const totalPages = Math.ceil(response.pagination.total / pageSize);
const currentPage = Math.floor(response.pagination.offset / pageSize) + 1;
const hasNext = response.pagination.offset + response.data.length < response.pagination.total;
```

## GraphQL equivalent

For the GraphQL way of paginating — with `<Table>Connection(first, after)`
returning `{ edges { node, cursor }, pageInfo, totalCount }` — see the
[GraphQL overview](../graphql/index.md).

## Limits

- `limit` is clamped to `app.max-rows` in the server config (default 30).
  Passing `limit=100` when the cap is 30 silently caps at 30. `limit=0` answers no rows
  (with `Prefer: count=exact`, still the total, its range `*/total`).
- One answer is also bounded in bytes: `app.max-answer-bytes` (default 8 MiB, PostgreSQL, MongoDB and
  DocumentDB; `APP_MAX_ANSWER_BYTES`) and `app.max-answer-bytes-mysql` (default 12 MiB; `APP_MAX_ANSWER_BYTES_MYSQL`).
  Over it the request is refused with `413` and code `result_too_large` (GraphQL: an error carrying that code):
  select fewer columns or lower the limit. A SQL write that would answer more is rolled back; MongoDB and DocumentDB
  have no transaction there, so when the write was already saved the message says so and the refusal carries
  `saved: true` (REST body; GraphQL `extensions`): do not send it again. A write that asks for no rows back
  (no `Prefer: return=representation`) does not gather them, except a bulk `PATCH` on MongoDB and DocumentDB: it is
  judged on every document it reaches before the first is changed, so it is refused, and nothing is changed, when those
  documents are over the limit.
- `limit` and `offset` must be non-negative integers; anything else is refused with `400`.
- `offset` is uncapped but beware: `OFFSET 1000000` reads and discards a
  million rows before returning the next page. Prefer cursor-style
  pagination for deep offsets.
