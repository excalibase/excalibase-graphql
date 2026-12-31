# excalibase-graphql

Automatic GraphQL and REST API generation from PostgreSQL and MySQL databases.

## TL;DR

```bash
helm install my-release ./helm/excalibase-graphql \
  --set database.url=jdbc:postgresql://postgres:5432/mydb \
  --set database.username=app_user \
  --set database.password=secret \
  --set app.projectId=my-project \
  --set app.security.auth.jwksUrl=https://auth.example.com/.well-known/jwks.json
```

## Multi-Tenant Mode

For JWT verification with a JWKS endpoint (ES256 tokens, audience `excalibase:<projectId>`, a top-level `role` claim, as excalibase-auth mints them; for Auth0, Cognito or Keycloak see the `jwt:` section in `deploy/standalone/README.md`):

```bash
helm install my-release ./helm/excalibase-graphql \
  --set app.security.jwtEnabled=true \
  --set app.security.auth.jwksUrl=https://auth.example.com/.well-known/jwks.json
```

For full multi-tenant mode with per-tenant database routing:

```bash
helm install my-release ./helm/excalibase-graphql \
  --set app.security.jwtEnabled=true \
  --set app.security.auth.jwksUrl=https://auth.example.com/.well-known/jwks.json \
  --set app.security.multiTenant.provisioningUrl=https://vault.internal/api \
  --set app.security.multiTenant.provisioningPat=my-vault-pat
```

Which schemas and tables a role is served is set by the permissions of the role; `app.allowedSchema` does not limit it at the moment. A `service` role, and an engine with authentication off, are served every schema the database login can read.

In multi-tenant mode, `database.url` is optional and never serves a project: every `/{projectId}/` request is routed to that project's own database, and a project the provisioning vault does not know is a 404.

## Deployment topology (bare metal)

The chart is single-node-safe by default and ships an HA preset (`values-ha.yaml`).
WebSocket subscriptions are long-lived, so the chart includes a heartbeat
(`websocket.heartbeatSeconds`), graceful shutdown + preStop drain, a rolling
strategy that keeps capacity up, and opt-in PDB / pod anti-affinity for HA.

### Ingress vs Gateway API

The community `ingress-nginx` is being retired; **Gateway API** is its CNCF
successor. Set `gatewayApi.enabled=true` to render an `HTTPRoute` (+ optional
`Gateway` and, for Envoy Gateway, a `ClientTrafficPolicy` for the WS idle
timeout). The classic `ingress.*` path still works for controllers that consume
the `Ingress` resource (Traefik, HAProxy, Contour). WebSocket upgrades work
automatically on all of them; with the 25s heartbeat you survive the default
idle timeout on every common controller — only raise it where the path is short
(GKE BackendConfig 30s, AWS ALB 60s).

### Single node (e.g. one OVH dedicated server)

```bash
helm install excalibase ./helm/excalibase-graphql \
  --set database.url=jdbc:postgresql://postgres:5432/mydb \
  --set database.existingSecret=excalibase-db \
  --set gatewayApi.enabled=true \
  --set gatewayApi.hostnames[0]=api.example.com
```

Leave `podDisruptionBudget` and `podAntiAffinity` off — a PDB over a single
replica makes the pod non-evictable and blocks node drain.

### 3-node HA

```bash
helm install excalibase ./helm/excalibase-graphql -f values-ha.yaml \
  --set database.url=jdbc:postgresql://postgres:5432/mydb \
  --set database.existingSecret=excalibase-db
```

### Cluster prerequisites (one-time, NOT created by this chart)

Bare metal has no cloud load balancer, so external traffic needs:

1. **Gateway API CRDs** —
   `kubectl apply -f https://github.com/kubernetes-sigs/gateway-api/releases/latest/download/standard-install.yaml`
2. **A Gateway controller** — e.g. Envoy Gateway
   (`helm install eg oci://docker.io/envoyproxy/gateway-helm -n envoy-gateway-system --create-namespace`)
3. **MetalLB** to give the Envoy Service an external IP — your VPS public IP on
   a single node, or a floating VIP across the 3-node cluster.

## Parameters

### Image

| Parameter | Description | Default |
|-----------|-------------|---------|
| `image.repository` | Container image repository | `excalibase/excalibase-graphql` |
| `image.tag` | Container image tag | `latest` |
| `image.pullPolicy` | Image pull policy | `IfNotPresent` |
| `imagePullSecrets` | Image pull secrets | `[]` |

### Database

| Parameter | Description | Default |
|-----------|-------------|---------|
| `database.url` | JDBC URL (auto-detects postgres/mysql from prefix). Leave empty for multi-tenant only mode | `""` |
| `database.type` | Override auto-detection (`postgres` or `mysql`) | `""` |
| `database.username` | Database username (ignored if `existingSecret` set) | `""` |
| `database.password` | Database password (ignored if `existingSecret` set) | `""` |
| `database.existingSecret` | Name of existing Secret with DB credentials | `""` |
| `database.existingSecretUsernameKey` | Key in existing Secret for username | `username` |
| `database.existingSecretPasswordKey` | Key in existing Secret for password | `password` |

### Application

| Parameter | Description | Default |
|-----------|-------------|---------|
| `app.allowedSchema` | Written to `APP_SCHEMAS`. At the moment it does not limit what is served; the [permissions of the role](../../docs/features/permissions.md) do; a `service` role, or an engine with authentication off, gets every schema the database login can read | `public` |
| `app.port` | Server port (must match `service.port`) | `10000` |
| `app.cache.schemaTtlMinutes` | TTL for schema introspection cache and public key cache (minutes) | `30` |

### Security / JWT / Multi-Tenant

| Parameter | Description | Default |
|-----------|-------------|---------|
| `app.projectId` | Single-database mode: the one project served; required unless `multiTenant.provisioningUrl` is set. Other path projects → 404 | `""` |
| `app.security.jwtEnabled` | JWT verification, on by default; needs `auth.jwksUrl` or `auth.hmacSecret` or the pod refuses to start. Invalid tokens → 401, missing tokens are anonymous | `true` |
| `app.security.insecureDevMode` | Local development only: required to run with `jwtEnabled=false`; logged at ERROR | `false` |
| `app.security.auth.jwksUrl` | JWKS endpoint URL of excalibase-auth (ES256) (Mode 2/3) | `""` |
| `app.security.auth.jwksTtlSeconds` | How long a signing key the auth service stopped publishing is still trusted, in seconds | `30` |
| `app.security.multiTenant.provisioningUrl` | Provisioning API URL for per-tenant DB credentials (Mode 3 only) | `""` |
| `app.security.multiTenant.provisioningPat` | PAT for provisioning API (use `multiTenant.existingSecret` in production) | `""` |
| `app.security.multiTenant.existingSecret` | Name of existing Secret containing the provisioning PAT | `""` |
| `app.security.multiTenant.existingPatKey` | Key in existing Secret for provisioning PAT | `provisioning-pat` |
| `app.tenantDb.sslmode` | `verify-full` (client certificate from the vault record, server verified) or `disable` (password only, tenants without TLS) | `verify-full` |

### NATS CDC (Change Data Capture)

| Parameter | Description | Default |
|-----------|-------------|---------|
| `app.nats.enabled` | Enable NATS subscription for CDC events (from excalibase-watcher) | `false` |
| `app.nats.url` | NATS server URL | `nats://nats:4222` |
| `app.nats.streamName` | NATS JetStream stream name | `CDC` |
| `app.nats.subjectPrefix` | NATS subject prefix for CDC events | `cdc` |

### HikariCP Connection Pool

Pool size formula: `(target_db_CPU x 2 + 1) / replicas`. With multi-tenant routing, each tenant database gets its own pool.

| Parameter | Description | Default |
|-----------|-------------|---------|
| `hikari.maximumPoolSize` | Max connections per datasource | `10` |
| `hikari.minimumIdle` | Min idle connections per datasource | `3` |
| `hikari.connectionTimeout` | Connection timeout (ms) | `10000` |
| `hikari.idleTimeout` | Idle connection timeout (ms) | `300000` |
| `hikari.maxLifetime` | Max connection lifetime (ms) | `900000` |

### Request threads

The parameter names come from the earlier build.

| Parameter | Description | Default |
|-----------|-------------|---------|
| `tomcat.threadsMax` | Max request threads (carrier threads with Virtual Threads) | `200` |
| `tomcat.threadsMinSpare` | Min spare threads | `10` |
| `tomcat.connectionTimeout` | Connection timeout (ms) | `20000` |

### Connection bound

The connection limit and accept queue are derived from the CPUs the container has, so one setting fits any pod size.

| Parameter | Description | Default |
|-----------|-------------|---------|
| `overload.enabled` | Bound open connections by CPU count; `false` keeps the HTTP server's own defaults | `true` |
| `overload.maxConnectionsPerCpu` | Open connections (HTTP and websocket) per CPU | `256` |
| `overload.acceptCountPerCpu` | Accept queue length per CPU | `256` |
| `overload.admissionWaitMs` | How long a connection over the limit waits for a slot before a 503 | `250` |
| `overload.waitQueuePerCpu` | Connections per CPU over the limit that may wait at once; more get a 503 immediately (`-1` = same as `maxConnectionsPerCpu`) | `-1` |
| `overload.maxKeepAliveRequests` | Requests per keep-alive connection before the server closes it | `20` |
| `overload.keepAliveTimeoutMs` | Idle keep-alive time before the connection gives its slot back; with every slot taken, a newcomer takes the longest idle one after half a second | `75000` |
| `management.port` | Actuator port used by the probes; outside the bound, not published by the Service | `8081` |

The effective values are logged once at startup.

### JVM

| Parameter | Description | Default |
|-----------|-------------|---------|
| `jvm.opts` | Extra JVM flags via `JAVA_TOOL_OPTIONS`. Empty uses the image defaults (G1, 25-60% of container memory). Do not add a collector flag: the image already selects G1 and two collectors stop the JVM from starting | `""` |
| `virtualThreads.enabled` | Enable Java 25 Virtual Threads | `true` |

### Resources & Scaling

| Parameter | Description | Default |
|-----------|-------------|---------|
| `resources.limits.cpu` | CPU limit | `500m` |
| `resources.limits.memory` | Memory limit | `1Gi` |
| `resources.requests.cpu` | CPU request | `250m` |
| `resources.requests.memory` | Memory request | `512Mi` |
| `replicaCount` | Number of replicas | `1` |
| `autoscaling.enabled` | Enable HPA | `false` |
| `autoscaling.minReplicas` | Min replicas | `1` |
| `autoscaling.maxReplicas` | Max replicas | `5` |
| `autoscaling.targetCPUUtilizationPercentage` | Target CPU utilization | `70` |

### Networking

| Parameter | Description | Default |
|-----------|-------------|---------|
| `service.type` | Service type | `ClusterIP` |
| `service.port` | Service port | `10000` |
| `ingress.enabled` | Enable ingress | `false` |
| `ingress.className` | Ingress class name | `""` |
| `ingress.hosts` | Ingress hosts | `[{host: excalibase.local, paths: [{path: /, pathType: Prefix}]}]` |
| `ingress.tls` | Ingress TLS configuration | `[]` |

### Probes

| Parameter | Description | Default |
|-----------|-------------|---------|
| `livenessProbe.initialDelaySeconds` | Liveness probe initial delay | `30` |
| `livenessProbe.periodSeconds` | Liveness probe period | `15` |
| `readinessProbe.initialDelaySeconds` | Readiness probe initial delay | `20` |
| `readinessProbe.periodSeconds` | Readiness probe period | `10` |

### Extra Configuration

| Parameter | Description | Default |
|-----------|-------------|---------|
| `extraEnv` | Additional environment variables | `[]` |
| `extraVolumes` | Additional volumes | `[]` |
| `extraVolumeMounts` | Additional volume mounts | `[]` |
| `podAnnotations` | Pod annotations | `{}` |
| `podLabels` | Pod labels | `{}` |
| `nodeSelector` | Node selector | `{}` |
| `tolerations` | Tolerations | `[]` |
| `affinity` | Affinity rules | `{}` |

## Vault API Contract

When `jwtEnabled: true`, the app fetches credentials from:

```
GET {provisioningUrl}/vault/secrets/projects/{orgSlug}/{projectName}/credentials/excalibase_app
Authorization: Bearer {provisioningPat}
```

Expected response:
```json
{
  "host": "db-host.svc.cluster.local",
  "port": "5432",
  "database": "app",
  "username": "excalibase_app",
  "password": "...",
  "sslcert": "-----BEGIN CERTIFICATE-----...",
  "sslkey": "-----BEGIN PRIVATE KEY-----...",
  "sslrootcert": "-----BEGIN CERTIFICATE-----..."
}
```

With `app.tenantDb.sslmode: verify-full` (the default) the engine connects with `sslcert` (CN = role) and
`sslkey` (unencrypted PKCS#8 PEM) and verifies the server against `sslrootcert`; a record without all three is
refused. Pools are rebuilt from a freshly fetched record at least hourly (sooner when
`app.cache.schema-ttl-minutes` is lower), so renewed certificates need no restart. `disable` connects with
the password only and is meant for tenants without TLS.
