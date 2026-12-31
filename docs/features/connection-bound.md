# Connection bound

The engine limits open connections to what the CPUs it has can serve. Past the limit a client waits briefly for a slot (at most `app.overload.admission-wait-ms`); if none frees, or the wait queue (as long as the bound itself) is full, it is refused at once with `503 Service Unavailable`, `Retry-After` (1 to 3 seconds, spread so refused clients do not return together) and a GraphQL-shaped body (`{"errors":[{"message":...,"extensions":{"code":"SERVICE_OVERLOADED"}}]}`). A WebSocket upgrade over the limit gets the same 503. Nothing is left to time out, so the admitted ones keep their speed and memory stays flat.

| Setting (env) | Default | Meaning |
|---|---|---|
| `app.overload.enabled` (`APP_OVERLOAD_ENABLED`) | `true` | `false` keeps the HTTP server's own defaults |
| `app.overload.max-connections-per-cpu` (`APP_OVERLOAD_MAX_CONNECTIONS_PER_CPU`) | `256` | open connections per CPU, websockets included |
| `app.overload.accept-count-per-cpu` (`APP_OVERLOAD_ACCEPT_COUNT_PER_CPU`) | `256` | kernel accept backlog per CPU (absorbs a burst; excess connections are accepted and refused) |
| `app.overload.max-keep-alive-requests` (`APP_OVERLOAD_MAX_KEEP_ALIVE_REQUESTS`) | `20` | requests before the server closes a keep-alive connection |
| `app.overload.wait-queue-per-cpu` (`APP_OVERLOAD_WAIT_QUEUE_PER_CPU`) | same as max-connections-per-cpu | connections per CPU over the bound that may wait at once; more are refused immediately |
| `app.overload.admission-wait-ms` (`APP_OVERLOAD_ADMISSION_WAIT_MS`) | `250` | how long a connection over the bound waits for a slot before the 503; `0` refuses at once |
| `app.overload.keep-alive-timeout-ms` (`APP_OVERLOAD_KEEP_ALIVE_TIMEOUT_MS`) | `75000` | idle time before a connection gives its slot back; with every slot taken the longest idle one, idle for half a second or more, gives it to a newcomer |
| `app.overload.max-project-share-percent` (`APP_OVERLOAD_MAX_PROJECT_SHARE_PERCENT`) | `75` | multi-tenant only: most of the bound one project's requests may hold; `100` = no limit |
| `app.overload.max-client-share-percent` (`APP_OVERLOAD_MAX_CLIENT_SHARE_PERCENT`) | `40` | most of the bound one client address may hold with requests it is still sending, and most of it one address may hold with requests to one project; `100` = no limit |
| `app.overload.request-body-timeout-seconds` (`APP_OVERLOAD_REQUEST_BODY_TIMEOUT_SECONDS`) | `120` | the whole body of a request has this long to arrive, then `408` and the connection is closed; `0` = no deadline |

The effective values and the CPU count are logged once at startup. `server.tomcat.max-connections` and `server.tomcat.accept-count` (settings of the earlier build) are not read; use the per-CPU settings.

## One client address's share

One address may hold at most 40% of the slots with requests it is still sending, and at most 40% with requests to one project; several busy ones shrink together, by the same rule as for projects below. It is not a limit on everything one address can hold. A request that is still being sent counts for its address alone, whatever project it names. Once it is whole it counts for the address and its project together, until the answer is written out: servers of many customers can share one address, so the calls waiting on one project's database are not counted against the other projects there. Over the share the answer is `429` with `Retry-After` and the code `CLIENT_OVER_SHARE`; the request is not run. Refusals are counted in `excalibase.connections.client.over.share`.

The address is the last `X-Forwarded-For` entry when the peer is on a private network (your proxy), otherwise the peer itself. IPv6 clients are counted by their /64. **A proxy that sends no `X-Forwarded-For` makes all its clients one address:** let it send the header, or set the share to `100`. Behind a CDN, let your proxy pass on the visitor's address, not the CDN's; otherwise all visitors behind one CDN address share one limit.

## One project's share (multi-tenant)

On an engine that serves several projects, a busy project (or one whose database has stopped answering) would otherwise hold every slot with requests that only wait, and the others would get the 503. Each project is therefore held to a share of the requests being served at once: it may start another while it has fewer in flight than a multiple of what is still free. At the default 75, one busy project alone has at most 75% of the bound being served, two at about 43% each, four at about 23% each, and something is always free for a project that asks for little.

A request over the share is answered `429 Too Many Requests` with `Retry-After` and `{"errors":[{"message":"This project is over its share of the server, retry shortly","extensions":{"code":"PROJECT_OVER_SHARE"}}]}`. A connection has one request being answered at a time: what a client sends behind it waits, nothing more is read, and it is then taken as a new request, counted for its own project. A request counts only once its whole body has arrived; while a body is on its way it holds its connection's place in the global bound and nothing of the share. A refused request is answered before the project is looked up or a token is checked, and is not run, so a refused write was not applied. A refusal of a body over 64 KB, or one sent with `Expect: 100-continue`, closes the connection. WebSockets keep their own caps and are not counted. The share is per engine copy; copies do not coordinate. Refusals are counted in `excalibase.connections.over.share`.

At the default 120 seconds the largest body accepted (`app.max-request-body`, 8 MB) needs about 70 KB/s (0.56 Mbit/s) from the sender; raise the deadline together with the size limit.

Requests sent under a database's `db-` id and under its internal id (`app.canonical-db-ids`) are counted as two projects, so such a database can hold up to two shares.

Which project is refused is logged (`project_over_share`, with the count), at most once a minute for each.

The share limits requests whose connection is open. Work that goes on after its caller has hung up is not counted.

A request of up to 64 KB whose body has not all arrived when the engine stops, or one still waiting behind another, is dropped with its connection and is not run.

A single-project engine has no share. If the handler pool is platform threads (`spring.threads.virtual.enabled=false`) and smaller than the bound, the share is of the pool.

## Health and metrics port

Actuator (`/actuator/health`, `/actuator/metrics`) is served on its own port, `management.server.port` (`MANAGEMENT_SERVER_PORT`, default `8081`), which the bound does not apply to. Probes therefore keep answering when the main port is full. This port has no authentication: publish it to the kubelet or loopback only, never through an ingress or a public port mapping. The engine refuses to start when `MANAGEMENT_SERVER_PORT` equals `SERVER_PORT`, since the actuator would then answer on the public listener.

The bound is visible as `tomcat.connections.config.max` and `tomcat.connections.current` on that port (the metric names are kept from the earlier build).

Refusals are counted in `excalibase.connections.refused` (Prometheus `excalibase_connections_refused_connections_total`), and `excalibase.connections.waiting` shows the queue.

A burst above about 2x the bound (the wait queue is as long as the bound by default) gets an immediate 503; on a small pod, raise `app.overload.wait-queue-per-cpu` (or the per-CPU bound) to queue more of it, or lower it to refuse sooner.

A keep-alive connection idling between requests keeps its slot until the keep-alive timeout, so that a client or proxy that pauses does not send its next request into a connection that is being closed. That holds while there is room: a connection that finds every slot taken gets the longest idle one closed for it, and a connection that reaches half a second idle while the server is full is closed then. Under a full server a client that reuses a connection just as it is closed can still lose that request. Keep the timeout longer than the idle time of the proxy in front. At most as many refusals as the bound are in flight at once; past that a connection is dropped without an answer (so no Retry-After) but still counted. A wait above 5 s is logged as a warning at startup, since most clients give up first.
