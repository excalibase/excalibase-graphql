# Connection bound

The engine limits open connections to what the CPUs it has can serve. Past the limit a client waits briefly for a slot (at most `app.overload.admission-wait-ms`); if none frees, or the wait queue (as long as the bound itself) is full, it is refused at once with `503 Service Unavailable`, `Retry-After` (1 to 3 seconds, spread so refused clients do not return together) and a GraphQL-shaped body (`{"errors":[{"message":...,"extensions":{"code":"SERVICE_OVERLOADED"}}]}`). A WebSocket upgrade over the limit gets the same 503. Nothing is left to time out, so the admitted ones keep their speed and memory stays flat.

| Setting (env) | Default | Meaning |
|---|---|---|
| `app.overload.enabled` (`APP_OVERLOAD_ENABLED`) | `true` | `false` keeps Tomcat's own defaults |
| `app.overload.max-connections-per-cpu` (`APP_OVERLOAD_MAX_CONNECTIONS_PER_CPU`) | `256` | open connections per CPU, websockets included |
| `app.overload.accept-count-per-cpu` (`APP_OVERLOAD_ACCEPT_COUNT_PER_CPU`) | `256` | kernel accept backlog per CPU (absorbs a burst; excess connections are accepted and refused) |
| `app.overload.max-keep-alive-requests` (`APP_OVERLOAD_MAX_KEEP_ALIVE_REQUESTS`) | `20` | requests before the server closes a keep-alive connection |
| `app.overload.wait-queue-per-cpu` (`APP_OVERLOAD_WAIT_QUEUE_PER_CPU`) | same as max-connections-per-cpu | connections per CPU over the bound that may wait at once; more are refused immediately |
| `app.overload.admission-wait-ms` (`APP_OVERLOAD_ADMISSION_WAIT_MS`) | `250` | how long a connection over the bound waits for a slot before the 503; `0` refuses at once |
| `app.overload.keep-alive-timeout-ms` (`APP_OVERLOAD_KEEP_ALIVE_TIMEOUT_MS`) | `5000` | idle time before a connection gives its slot back |
| `app.overload.max-project-share-percent` (`APP_OVERLOAD_MAX_PROJECT_SHARE_PERCENT`) | `75` | multi-tenant only: most of the bound one project's requests may hold; `100` = no limit |

The effective values and the CPU count are logged once at startup. `server.tomcat.max-connections` and `server.tomcat.accept-count` no longer have an effect while the bound is enabled; use the per-CPU settings.

## One project's share (multi-tenant)

On an engine that serves several projects, a busy project (or one whose database has stopped answering) would otherwise hold every slot with requests that only wait, and the others would get the 503. Each project is therefore held to a share of the requests being served at once: it may start another while it has fewer in flight than a multiple of what is still free. At the default 75, one busy project alone stops at 75% of the bound, two at about 43% each, four at about 23% each, and something is always free for a project that asks for little.

A request over the share is answered `429 Too Many Requests` with `Retry-After` and `{"errors":[{"message":"This project is over its share of the server, retry shortly","extensions":{"code":"PROJECT_OVER_SHARE"}}]}`. It is answered before the project is looked up or a token is checked, and nothing of it is run, so a refused write was not applied. WebSockets keep their own caps and are not counted. The share is per engine copy; copies do not coordinate. Refusals are counted in `excalibase.requests.over.share`.

A single-project engine has no share. If the handler pool is platform threads (`spring.threads.virtual.enabled=false`) and smaller than the bound, the share is of the pool.

## Health and metrics port

Actuator (`/actuator/health`, `/actuator/metrics`) is served on its own port, `management.server.port` (`MANAGEMENT_SERVER_PORT`, default `8081`), which the bound does not apply to. Probes therefore keep answering when the main port is full. This port has no authentication: publish it to the kubelet or loopback only, never through an ingress or a public port mapping. The engine refuses to start when `MANAGEMENT_SERVER_PORT` equals `SERVER_PORT`, since the actuator would then answer on the public listener.

The bound is visible as `tomcat.connections.config.max` and `tomcat.connections.current` on that port.

Refusals are counted in `excalibase.connections.refused` (Prometheus `excalibase_connections_refused_connections_total`), and `excalibase.connections.waiting` shows the queue.

A burst above about 2x the bound (the wait queue is as long as the bound by default) gets an immediate 503; on a small pod, raise `app.overload.wait-queue-per-cpu` (or the per-CPU bound) to queue more of it, or lower it to refuse sooner.

A keep-alive connection idling between requests keeps its slot until the keep-alive timeout. At most as many refusals as the bound are in flight at once; past that a connection is dropped without an answer (so no Retry-After) but still counted. A wait above 5 s is logged as a warning at startup, since most clients give up first.
