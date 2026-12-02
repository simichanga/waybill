# Infrastructure

What `docker compose up` starts, who can reach what, and where each piece
is configured. Everything here is the dev stack; production deployment is
increment 11 on the [roadmap](roadmap.md). The decisions are in
[architecture.md](architecture.md), "Deployment".

## Containers

| Service | Image | Job | Host address | Memory |
|---|---|---|---|---|
| `caddy` | `caddy:2.11.9-alpine` | The edge proxy, the one way in | `:80`, open to the network | 32 MB |
| `web` | built from `frontend/` | Serves the SPA | none | 32 MB |
| `app` | built from `backend/` | The Spring Boot API, with the dev seed mounted at `/seed` | none | 1 GB |
| `keycloak` | built from `keycloak/` (26.8.2 plus our theme) | Accounts and login pages | `127.0.0.1:8180` (admin console) | 1.5 GB |
| `postgres` | `postgres:18-alpine` | Two databases: `awb` and `keycloak` | `127.0.0.1:5432` | 512 MB |
| `redis` | `redis:7-alpine` | Sessions, rate limit counters | `127.0.0.1:6379` | 256 MB |
| `cache-redis` | `redis:7-alpine` | The lookup cache: `allkeys-lru` in 192 MB, nothing on disk | `127.0.0.1:6380` | 256 MB |
| `rabbitmq` | `rabbitmq:4-management-alpine` | Scan queue, plus the shovel plugin (`rabbitmq/enabled_plugins`) | `127.0.0.1:5672`, UI `127.0.0.1:15672` | 1 GB |
| `mailpit` | `axllent/mailpit:v1.32.0` | Catches Keycloak's emails, staging's too | `127.0.0.1:8025` (UI), `127.0.0.1:1025` (SMTP) | 64 MB |
| `zipkin` | `openzipkin/zipkin:3.6.1` | Traces, in memory: the newest 100000 spans in a 384 MB heap | `127.0.0.1:9411` | 768 MB |
| `prometheus` | `prom/prometheus:v3.16.0` | Scrapes and stores metrics | `127.0.0.1:9090` | 512 MB |
| `grafana` | `grafana/grafana:11.4.0` | Dashboards | `127.0.0.1:3001` | 256 MB |
| `devtools` | `caddy:2.11.9-alpine` | The dev tools page | `127.0.0.1:8000` | 32 MB |
| `docs` | built from `docs/site/` | This documentation as a site | `127.0.0.1:8083` | 32 MB |
| `pgweb` | `sosedoff/pgweb:0.17.0` | Read-only Postgres browser | `127.0.0.1:8081` | 64 MB |
| `redis-commander` | `ghcr.io/joeferner/redis-commander:0.9.1` | Read-only Redis browser | `127.0.0.1:8082` | 128 MB |

The dev tools page at `http://localhost:8000/` links every one of these
with its dev login and shows whether it answers.

The memory limits are about twice what each service idles at, so a leak
or a bad heap setting fails locally first. There are no CPU limits; they
would only slow down the JVMs' startup.

Grafana is on 3001, not its usual 3000, because something else on the
first dev machine held 3000 and Docker Desktop lost the bind race without
an error.

## Who can reach what

```mermaid
flowchart LR
    subgraph NET["LAN, tailnet"]
        Other["Another device"]
    end
    subgraph HOST["This machine"]
        Dev["Your browser, tools"]
    end
    subgraph COMPOSE["Compose network"]
        Caddy["caddy :80"]
        Web["web :80"]
        App["app :8080, :9000"]
        KC["keycloak :8080"]
        Tools["postgres, redis, rabbitmq,<br/>mailpit, zipkin, prometheus,<br/>grafana, devtools, docs, ..."]
    end
    Other -->|"port 80 only"| Caddy
    Dev -->|"port 80"| Caddy
    Dev -->|"127.0.0.1 ports"| Tools
    Dev -->|"127.0.0.1:8180, admin"| KC
    Caddy --> Web
    Caddy --> App
    Caddy -->|"awb-dev realm only"| KC
```

- **Port 80 is the only one open to the network.** Everything else is
  published on `127.0.0.1`, because the dev machine sits on a LAN and a
  tailnet and several tools (Mailpit, Prometheus, the devtools page) have
  no login or show the dev logins.
- **The app publishes no port at all.** Tomcat trusts `X-Forwarded-For`
  from any private address, and a request from the host would arrive from
  Docker's gateway, a private address, able to set its own. Through Caddy,
  the forwarded headers are always Caddy's.
- **Keycloak's public pages go through the edge**; its admin console and
  master realm are only on `127.0.0.1:8180`.
- **Redis has a password** (`REDIS_PASSWORD`), since it holds the session
  tokens. The cache Redis has its own (`CACHE_REDIS_PASSWORD`).

To use a loopback tool from another device, forward its port, for
example `tailscale serve --bg --http=8083 http://127.0.0.1:8083`, and turn
it off afterwards (`tailscale serve --http=8083 off`).

## The edge proxy

`caddy/Caddyfile`, on port 80. All of the browser's traffic goes through
it, on one origin:

| Path | Goes to | Why |
|---|---|---|
| `/api/*` | `app:8080` | The API |
| `/.well-known/oauth-protected-resource*` | `app:8080` | Linked from every 401 |
| `/docs`, `/docs/*` | `app:8080` | The API reference (springdoc) |
| `/oauth2/*`, `/login/oauth2/*`, `/logout` (exact) | `app:8080` | The browser login |
| `/auth/realms/awb-dev`, `/auth/realms/awb-dev/*`, `/auth/resources/*` | `keycloak:8080` | Keycloak's pages, tokens, theme files |
| any other `/auth/*` | `404` | The admin console and master realm stay off the public origin |
| everything else | `web:80` | The SPA. `WEB_UPSTREAM` swaps in the Vite dev server |

`/logout` is matched exactly so that back-channel logout
(`/logout/connect/...`) can't be reached from outside: only Keycloak calls
it, on the compose network.

The proxy stays thin: routing and forwarded headers, TLS once there is
some. Security headers come from whatever serves the response, Spring
Security for the API and the `web` container for the SPA. After editing a
bind-mounted Caddyfile, `docker compose restart caddy` (or `devtools`);
`up -d` doesn't pick up the change.

### Traffic that never touches the edge

| From | To | What |
|---|---|---|
| `app` | `keycloak:8080` | Signing keys, code exchange, token refresh |
| `keycloak` | `app:8080/logout/connect/back-channel/keycloak` | Back-channel logout |
| `keycloak` | `mailpit:1025` | Email over SMTP |
| `prometheus` | `app:9000/actuator/prometheus` | Metrics, every 5 seconds |
| `app` | `zipkin:9411` | Traces |
| `app` | `postgres`, `redis`, `cache-redis`, `rabbitmq` | Data, sessions, the lookup cache, the queue |

## Startup order

`depends_on` with health conditions: Postgres, both Redis instances,
RabbitMQ and Keycloak must be healthy before the app starts. Keycloak's first boot
creates its schema and imports the realm, which takes up to a couple of
minutes, so its healthcheck has a 120 second start period. If `up` gives
up on a slow machine anyway, run it again; it continues from where it
stopped.

Healthchecks: the app's calls `/actuator/health/liveness` on 9000 through
bash's `/dev/tcp` (the image has no curl or wget), Postgres uses
`pg_isready` over TCP (a socket check passes too early on a fresh volume),
Keycloak checks its port accepts connections, `web` and `docs` fetch a
page.

## Configuration

Compose reads `.env` at the repo root, copied from `.env.example`.
Nothing in it is secret, and every variable is required: compose
substitutes an empty string for a missing one and carries on, so a
forgotten variable shows up as a service that fails to start or log in.
After a `git pull`, compare your `.env` with `.env.example`.

| Variable | Read by |
|---|---|
| `DB_NAME`, `DB_USER`, `DB_PASSWORD` | postgres, app, keycloak (its own database, same user), pgweb, devtools page |
| `REDIS_PASSWORD` | redis, app, redis-commander, devtools page |
| `CACHE_REDIS_PASSWORD` | cache-redis, app, redis-commander, devtools page |
| `RABBITMQ_USER`, `RABBITMQ_PASSWORD` | rabbitmq, app, devtools page |
| `KEYCLOAK_ADMIN_USER`, `KEYCLOAK_ADMIN_PASSWORD` | keycloak (bootstrap admin), devtools page |
| `KEYCLOAK_WEB_CLIENT_SECRET` | app. Must match `awb-web` in the realm file |
| `GRAFANA_ADMIN_USER`, `GRAFANA_ADMIN_PASSWORD` | grafana, devtools page |
| `PUBLIC_URL` (optional, default `http://localhost`) | keycloak (hostname, realm redirect URIs), app (expected issuer) |
| `WEB_UPSTREAM` (optional, shell only) | caddy, to proxy the Vite dev server |

The devtools container gets only the logins it displays, never all of
`.env`. How the app's own variables map to Spring properties is in
[backend.md](backend.md), "Configuration".

### PUBLIC_URL

The one name the stack answers to. Keycloak puts it in every token's
`iss`, the app expects exactly that issuer, and the realm only redirects
to it after login. To use the stack from another device, set it to the
address that device uses (a LAN address or a Tailscale name), reset the
realm so the redirect URIs are re-imported (root README, "Keycloak
realm"), and use that address on this machine too.

## Data that persists

Named volumes, kept by `docker compose down`, deleted by `down -v`:

| Volume | Holds |
|---|---|
| `postgres-18-data` | The app's database and Keycloak's, so registered accounts too |
| `redis-data` | Sessions and counters |
| `rabbitmq-data` | The scan queues and their messages |
| `prometheus-data`, `grafana-data` | Metrics history, Grafana state |
| `caddy-data` | Caddy's own state (certificates, once there is TLS) |

`postgres/init/keycloak.sql` creates the `keycloak` database, and only
runs when the Postgres volume is first created.

The Postgres volume is named after the major version, because a new major
can't open the old one's files and the 18 image won't start with a mount
at 17's path (`/var/lib/postgresql/data`). An existing dev volume from
before the move to 18, `postgres-data`, still holds the old data. The app
schema is rebuilt by Flyway; to keep the Keycloak accounts, dump them with
the 17 compose (`git stash` the move or check out the commit before it)
and restore them into 18 before Keycloak first starts on the new volume
(otherwise it imports the realm into the empty database and the restore
collides with it):

```
docker compose exec -T postgres pg_dump -U awb -Fc -f /tmp/kc.dump keycloak
docker compose cp postgres:/tmp/kc.dump kc.dump
# switch to the 18 compose, then
docker compose up -d --wait postgres
docker compose cp kc.dump postgres:/tmp/kc.dump
docker compose exec -T postgres pg_restore -U awb -d keycloak --no-owner --exit-on-error /tmp/kc.dump
```

Dump to a file inside the container, not through a shell redirect:
PowerShell 5.1 re-encodes binary output. Once that works,
`docker volume rm waybill_postgres-data`.

## Images

- `backend/`, `frontend/`, `keycloak/` and `docs/site/` are built locally,
  each with a multi-stage Dockerfile. Base images are pinned by digest, so
  a rebuild is repeatable; the price is bumping the digests by hand to get
  base-image fixes.
- The Keycloak tag must match `KEYCLOAK_IMAGE` in `backend/pom.xml`, which
  the tests use. The Postgres, Redis and RabbitMQ images there must match
  compose too.
- The docs image builds from the repo root (it includes the root README),
  narrowed to `docs/` and `README.md` by `docs/site/Dockerfile.dockerignore`.
- Postgres, Redis and RabbitMQ are pinned to a major version only
  (`postgres:18-alpine`, `redis:7-alpine`, `rabbitmq:4-management-alpine`,
  audit B1), the same tags the tests use.

## Not a production template

Keycloak runs `start-dev` with the dev realm and its committed secrets,
every tool has a default login, there is no TLS, and nothing is highly
available. Staging and production run `deploy/compose.yml` instead, with their own
Postgres image (WAL-G added), see [deployment.md](deployment.md). What is
already production-shaped: the app is stateless behind the proxy, the
images are layered and pinned, and the app has separate liveness and
readiness probes.
