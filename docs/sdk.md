# SDK — @excalibase/sdk

Official TypeScript client for Excalibase. Single package covers **auth**,
**GraphQL**, **REST**, and **Functions** (typed RPC) surfaces with helpers
and a persistent refresh-token session.

[:octicons-mark-github-16: excalibase/excalibase-sdk-js](https://github.com/excalibase/excalibase-sdk-js){ .md-button .md-button--primary }

## Why a first-party SDK

- **Auth done right** — password login, refresh-before-expiry, OAuth2 `/token`
  flow, API keys. No manual JWT wrangling.
- **One client for every protocol** — pick GraphQL, REST, or typed Functions
  (RPC) per call; same auth, same headers, same error types.
- **Typed search / vector** — `search`, `webSearch`, `vectorSearch` are
  first-class; autocomplete on the operator shape.
- **Works in the browser and Node** (≥18). ESM + CJS. Sub-10 KB gzipped core.
- **Codegen** — `excalibase-codegen` points at your running server and emits
  TypeScript types for every table. Your client code becomes schema-aware.

## Install

```bash
npm install @excalibase/sdk graphql-request
```

## Create a client

```ts
import { createClient, localStorageAdapter } from "@excalibase/sdk";

const db = createClient({
  url: "https://api.example.com",   // the platform's base URL, no project and no service path
  projectId: "my-project",     // the project's id
  key: "esk_pub_...",               // publishable key
  storage: localStorageAdapter(),  // or memoryStorageAdapter() for SSR
  autoRefreshToken: true,
});
```

!!! note "Browser origins"
    In the browser the request's `Origin` is set by the browser, not the SDK.
    The project must list the origins your app is served from (including
    `http://localhost:<port>` for local dev) or the call is blocked by CORS —
    see [CORS (per-project origins)](features/cors.md).

## Auth

```ts
await db.auth.signUp({ email, password, fullName });
await db.auth.signInWithPassword({ email, password });
await db.auth.signOut();

db.auth.onAuthStateChange((event, session) => { /* ... */ });
```

Supports API key exchange, OAuth2-style `/token`, and automatic refresh
before JWT expiry. See the [SDK README][sdk] for the full surface.

## GraphQL

```ts
const issues = await db.graphql.query<{ kanbanIssues: Issue[] }>(`
  {
    kanbanIssues(
      where: { status: { eq: "open" }, search_vec: { search: "stripe" } },
      limit: 10
    ) { id title priority }
  }
`);

await db.graphql.mutation<{ createKanbanIssue: Issue }>(`
  mutation ($input: CreateKanbanIssueInput!) {
    createKanbanIssue(input: $input) { id }
  }
`, { input: { title: "..." } });
```

Vector k-NN:

```ts
const nearby = await db.graphql.query(`
  {
    kanbanIssues(
      vector: { column: "embedding", near: [0.1, 0.2, 0.3], distance: "COSINE", limit: 5 }
    ) { id title }
  }
`);
```

## REST

```ts
// GET {url}/{projectId}/api/v1/customer?status=eq.active&limit=10
const customers = await db.rest.get("/customer?status=eq.active&limit=10");

// POST
await db.rest.post("/customer", { name: "Vu", status: "active" });
```

## Functions

A deployed function is reached by its id: `db.functions.invite(args)` calls the function whose id is `invite`, and
`db.functions.images.urls(args)` the one whose id is `images.urls`. The call sends `{"args": ...}` as the JSON body
and resolves to `data` when the function answers `{"data": ...}`. Functions hold logic; the data stays behind the
project's REST and GraphQL API shown above. A function has no database handle: when it needs data it calls that API
with a project key kept as a function secret.

```ts
// index.ts of the function `invite`
export default async (req: Request): Promise<Response> => {
  const { args } = await req.json();
  return Response.json({ data: { invited: args.email } });
};
```

Then from the client:

```ts
await db.functions.invite({ email: "vu@acme.com" });
```

## Codegen

Point `excalibase-codegen` at a running server and regenerate types whenever
your schema changes:

```bash
npx excalibase-codegen \
  --url http://localhost:10000 \
  --out src/generated/db.ts
```

Your generated `Database` type is the single source of truth for what
operators and fields are available on your specific DB. The SDK's
`createClient<Database>` picks up the generics and every query / filter is
type-checked at compile time.

## Errors

```ts
import { AuthError, NetworkError, ExcalibaseError } from "@excalibase/sdk";

try {
  await db.graphql.query("{ bogus }");
} catch (e) {
  if (e instanceof AuthError) { /* 401/403 */ }
  else if (e instanceof NetworkError) { /* transport failure */ }
  else if (e instanceof ExcalibaseError) { /* server error payload */ }
}
```

### Error codes

| Code | Where | Meaning |
|---|---|---|
| `permission_check_failed` | GraphQL `errors[].extensions.code`; REST `403` body `code` | A written row fails the role's permission `check`; the whole write rolled back. The message never contains database text. Reads are filtered silently and never raise. |
| `permission_denied` | REST `403` body `code` | The role holds no permission for this method's operation on a table it can see (or for `Prefer: count=`). |
| `missing_session_variable` / `invalid_session_variable` | GraphQL `errors[].extensions.code`; REST `400` body `code` | A permission needs a session variable the request lacks, or one its column type cannot hold. |
| `permissions_unavailable` | `503`, GraphQL-shaped body | The project's permissions cannot be read right now. |

See the [error contract](features/rls-architecture.md#error-contract).

## Realtime

`db.graphql.subscribe` opens the project's WebSocket (`graphql-transport-ws`), sends the session's token in
`connection_init` and delivers each change the caller's permissions cover. Turn realtime on for the table first
(see [Real-Time Subscriptions](features/subscriptions.md)).

```ts
const sub = db.graphql.subscribe(
  "subscription { publicOrdersChanges { operation table data } }",
  { next: (data) => console.log(data), error: (err) => console.warn("updates stopped", err) },
);
sub.unsubscribe();
```

## Roadmap

- [ ] Python SDK
- [ ] Dart SDK (Flutter-first)
- [ ] Typed filter builder variants per DB (PostgreSQL-only ops gated by `Database` generic)

## Links

- **GitHub**: [excalibase/excalibase-sdk-js][sdk]
- **npm**: [`@excalibase/sdk`](https://www.npmjs.com/package/@excalibase/sdk)
- **Issues / feedback**: [GitHub Issues](https://github.com/excalibase/excalibase-sdk-js/issues)

[sdk]: https://github.com/excalibase/excalibase-sdk-js
