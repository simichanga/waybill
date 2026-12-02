# Waybill

Parcel tracking and waybill backend for a fictional national postal
carrier, built the way I would build it for production: in small
increments, each one tested, documented and deployable. Java 25 and
Spring Boot 4 behind a React SPA, with Keycloak, Postgres, Redis and
RabbitMQ, all in Docker Compose.

The domain is real postal tracking: UPU S10 item numbers with check
digits, scan events from handhelds and integrators, bags that carry many
items, and a public lookup that has to hold up at a planned 1M items and
10M scans a day (see the volume targets in
[architecture.md](docs/architecture.md)).

![The sign in page, with the Keycloak login themed to match](docs/images/sign-in.png)

## What's in it

- **Track and Trace, both sides.** A public lookup
  (`GET /api/v1/tracking/{number}`) and a write API for machine clients
  (`POST /api/v1/tracking/events`, `POST /api/v1/tracking/bags`, OAuth2
  client credentials with a `tracking:write` scope).
- **Event ingestion over RabbitMQ.** One versioned JSON message per scan,
  quorum queues, publisher confirms, batch consumers with manual ack.
  Writes are batched in one transaction and deduplicated. Scans that
  arrive before the item exists are kept and adopted later, a bag scan
  that beats its manifest is held until the manifest arrives, and
  unwritable messages are parked with a reason for replay.
- **Postgres for volume.** Monthly partitions kept ready by the app,
  UUIDv7 keys, jOOQ over Flyway migrations, with a test that fails the
  build if the generated classes drift from the schema.
- **Caching that stays correct.** Redis in front of the lookup,
  invalidated after commit with a generation check against stale
  refills, `ETag`/`304`, coalesced misses, and it fails open.
- **Auth as a BFF.** Keycloak with a themed login (Keycloakify), browser
  sessions in Redis, token refresh, back-channel logout across replicas,
  CSRF on cookie requests. Bearer tokens for machine clients. The SPA
  never sees a token.
- **The request pipeline.** Per-IP flood guard plus per-caller-type rate
  limits in Redis (`429` with `Retry-After`), RFC 9457 problem responses
  for every error, structured ECS logs with trace ids, tracing to Zipkin,
  Prometheus metrics and a provisioned Grafana dashboard.
- **Delivery.** GitHub Actions builds and tests everything, scans the
  images with Trivy and pushes them to GHCR tagged by commit. A deploy
  script with rollback, one compose file for staging and production.
- **Recovery that is tested.** Nightly restic backups of both databases,
  a daily job that restores the latest into a throwaway Postgres, and
  WAL-G archiving for point-in-time recovery
  ([disaster-recovery.md](docs/disaster-recovery.md)).
- **Tests against real dependencies.** Testcontainers runs Postgres,
  Redis, RabbitMQ and Keycloak for the integration tests. SpotBugs,
  formatting checks and JaCoCo run in `mvnw verify`.

## Architecture

```mermaid
flowchart LR
    Browser["Browser"] --> Edge["Caddy edge proxy"]
    Integrator["Integrators,<br/>handhelds"] --> Edge
    Edge -->|"/ (pages)"| Web["React SPA"]
    Edge -->|"/api, /oauth2, /logout"| App["Spring Boot app"]
    Edge -->|"/auth"| KC["Keycloak"]
    App --> PG[("Postgres<br/>tracking data")]
    App --> Redis[("Redis<br/>sessions, rate limits")]
    App --> Cache[("Redis<br/>lookup cache")]
    App <-->|"scan and bag queues"| MQ[("RabbitMQ")]
    App -->|"checks tokens"| KC
    KC --> KCDB[("Postgres<br/>Keycloak")]
    App -.->|"traces"| Zipkin["Zipkin"]
    Prom["Prometheus"] -.->|"scrapes"| App
    Grafana["Grafana"] --> Prom
```

One origin behind the edge proxy, so no CORS and simple cookies. The app
and Keycloak publish no ports of their own. The app keeps no state of
its own (sessions are in Redis), so it can run as several replicas.

## Stack

| Area | Choice |
|---|---|
| Backend | Java 25, Spring Boot 4.2, Spring Security (OAuth2 client and resource server), jOOQ, Flyway |
| Data | PostgreSQL 18, Redis, RabbitMQ |
| Identity | Keycloak 26 with a Keycloakify theme |
| Frontend | React, TypeScript, Vite |
| Observability | Micrometer, Prometheus, Grafana, Zipkin, ECS JSON logs |
| Delivery | Docker Compose, Caddy, GitHub Actions, GHCR, Trivy |
| Recovery | restic, WAL-G |
| Tests | JUnit 5, Testcontainers, SpotBugs, JaCoCo |

## Docs

The decisions are written down as they are made, with the reasons and
what was rejected:

- [architecture.md](docs/architecture.md): the decision log
- [roadmap.md](docs/roadmap.md): what is done, in which increment, and
  what is deliberately deferred
- [overview.md](docs/overview.md): the system on one page
- [audit-2026-11-10.md](docs/audit-2026-11-10.md): a self-audit of the
  stack and what was fixed
- [docs/README.md](docs/README.md): the full index

With the stack running, the same docs are a searchable site on
`localhost:8083`.

The carrier is fictional. Romanian is the default UI language and
English the alternative, and the seed data uses Romanian place names.

## Quick start

1. Install JDK 25 and Docker Desktop (or Engine + Compose v2). No local
   Maven needed - `mvnw` is wrapped.
2. `cp .env.example .env` - required, not optional. Without it Postgres
   starts with an empty password and won't come up. An older `.env`
   needs `KEYCLOAK_WEB_CLIENT_SECRET` added (see `.env.example`).
3. `docker compose up -d --build`
4. `docker compose exec prometheus wget -qO- http://app:9000/actuator/health` -
   should come back `"status":"UP"`. Actuator is on port 9000, which isn't
   published to the host; the app image has no curl/wget, so this goes
   through the Prometheus container.
5. Get a token and call the one real endpoint:
   ```
   TOKEN=$(curl -s -X POST http://localhost/auth/realms/awb-dev/protocol/openid-connect/token \
     -d grant_type=client_credentials -d client_id=awb-backend -d client_secret=awb-backend-dev-secret \
     | grep -o '"access_token":"[^"]*"' | cut -d'"' -f4)

   curl localhost/api/v1/me -H "Authorization: Bearer $TOKEN"
   ```
   Same thing works from HTTPie/Postman/Insomnia: POST that token URL
   (form-encoded body), then GET `/api/v1/me` with the token as a Bearer
   header.
6. Look at what the request produced: traces at `localhost:9411` (Zipkin),
   metrics at `localhost:9090` (Prometheus) or `localhost:3001` (Grafana -
   not 3000, see architecture.md), logs via `docker compose logs -f app`.
   `localhost:8000` links every tool in the stack (the docs, app, Keycloak
   admin, Mailpit, Grafana, Prometheus, Zipkin, RabbitMQ, and read-only
   Postgres and Redis viewers), shows each one's dev login with a click to
   copy, and whether it answers. Every tool port is bound to `127.0.0.1`, so other
   devices on the LAN or tailnet reach only port 80. To use a tool from
   another device, forward its port (`ssh -L`, or `tailscale serve`).
7. Send 21+ requests in 10s from one machine and you'll get a `429` -
   that's the rate limiter, per source IP, before auth even runs.
8. There's also a seeded real user (not just the service client) for
   testing an actual login: swap the token request above for
   `grant_type=password -d username=test-user@example.com -d password=test-user-dev-password`.
   To add another test user, use Keycloak's admin console at
   `localhost:8180/auth` (login in `.env`) or its Admin API on that port
   (`/auth/admin/realms/awb-dev/users`). The edge on port 80 serves only
   the `awb-dev` realm and its theme files, never the admin console.
9. Log in from a browser: open `http://localhost/`, click sign in, and
   use the test user or create an account. Sign in and sign up are
   Keycloak's pages with our theme (`keycloak/theme`). Registration and
   password reset send email; it lands in Mailpit at `localhost:8025`,
   nothing goes out. You land back on
   the SPA, which shows your account from `/api/v1/me`; sign out ends
   Keycloak's session too. Use exactly `localhost`, not `127.0.0.1` or
   the machine's IP: the redirect URI follows the host you came in on,
   and the stack only accepts its configured name.
   To use it from another device (LAN, Tailscale), set `PUBLIC_URL` in
   `.env` to the address that device uses, e.g. `http://100.x.y.z`,
   reset Keycloak's realm (see "Keycloak realm" below), and use that
   address on this machine too.
10. `docker compose down -v` when you're done. An `.env` from before
    Redis got a password needs `REDIS_PASSWORD=awb` added (see
    `.env.example`), or the app can't log in to Redis.

Compose runs the dev defaults (`SPRING_PROFILES_ACTIVE: default` on the
app). The image itself defaults to `prod`, which needs `RATE_LIMIT_WINDOW`
(e.g. `10s`) and a capacity per bucket: `RATE_LIMIT_FLOOD`, `RATE_LIMIT_DOCS`,
`RATE_LIMIT_ANONYMOUS`, `RATE_LIMIT_USER`, `RATE_LIMIT_INTEGRATOR`. See
architecture.md, Deployment.

## Frontend dev server

`docker compose up` serves the built SPA from the `web` container. For
hot reload, run Vite on the host and point the edge proxy at it:

```
cd frontend
npm ci
npm run dev
# in another shell, from the repo root:
WEB_UPSTREAM=host.docker.internal:5173 docker compose up -d caddy
```

Keep using `http://localhost/` (or your `PUBLIC_URL`), not `:5173`, so
login redirects and cookies work the same as in compose. `docker compose up -d caddy`
without the variable switches back to the `web` container.

`npm run lint` and `npm run build` (type-check plus bundle) are what CI
runs.

## Keycloak theme

The sign in and sign up pages are a Keycloakify theme in
`keycloak/theme`, built into the Keycloak image. After changing it:

```
docker compose up -d --build keycloak
```

Accounts survive it: Keycloak keeps its data in its own Postgres
database. `npm run lint` and `npm run build` work
in `keycloak/theme` like in `frontend/`; building the jar itself
(`npm run build-keycloak-theme`) needs Maven, which the Docker build
has.

## Keycloak realm

Keycloak stores its state in a `keycloak` database in the compose
Postgres, so restarts and rebuilds keep registered accounts. The realm
file (`keycloak/realm-awb-dev.json`) is only imported while the realm
doesn't exist yet. After changing the realm file or `PUBLIC_URL`, reset
it (this deletes every account except the seeded test user):

```
docker compose stop keycloak
docker compose exec postgres psql -U awb -d awb -c "DROP DATABASE keycloak" -c "CREATE DATABASE keycloak"
docker compose up -d keycloak
```

The database is created on a fresh Postgres volume. A volume from before
this change needs it once:
`docker compose exec postgres psql -U awb -d awb -c "CREATE DATABASE keycloak"`.
`-U awb` is `DB_USER` from `.env`.

## Build and test without Docker Compose

```
cd backend
./mvnw clean verify
```

Spins up Postgres/Redis/RabbitMQ/Keycloak via Testcontainers and runs the
full test suite - health check, auth (401/200), rate limiting, the lot.
Needs Docker running.

`verify` also checks formatting, runs SpotBugs, and writes a coverage
report to `backend/target/site/jacoco/index.html`. If the format check
fails, `./mvnw spring-javaformat:apply` fixes it.

## Run CI locally

[act](https://github.com/nektos/act) runs `.github/workflows/ci.yml` in
Docker. From the repo root, on Docker Desktop:

```
act push --rm -P ubuntu-latest=catthehacker/ubuntu:act-latest \
  --container-daemon-socket /var/run/docker.sock \
  --env TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal
```

The socket flag gives the job container Docker for Testcontainers, and
the override lets it reach the containers it starts. In Git Bash, set
`MSYS_NO_PATHCONV=1` first or the socket path gets mangled.

## Layout

```
backend/     Spring Boot app (Maven, wrapper included)
frontend/    React SPA (Vite + TypeScript) and the web image serving it
caddy/       edge proxy config, the one origin on port 80
keycloak/    Keycloak image, dev realm and the login theme
postgres/    init script run on a fresh data volume
prometheus/  scrape config
grafana/     provisioned datasource and dashboards
devtools/    dev tools links page on port 8000
docs/        developer docs, architecture, roadmap; docs/site builds them into a site
```

## License

MIT, see the `LICENSE` file.
