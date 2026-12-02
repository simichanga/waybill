# Roadmap

Waybill is a parcel tracking and waybill system for a fictional national
postal carrier, built incrementally to production quality. It is framed
as the replacement for an older system: legacy behaviour informs it but
doesn't constrain it, and the old data is migrated once, never read at
runtime. Each increment should leave the app working and runnable
before the next one starts.

See also: [architecture.md](architecture.md) for why things are built the
way they are, root [README.md](../README.md) for how to run the project.

## Done

1. Backend skeleton: Spring Boot app, Docker, Postgres/Redis/RabbitMQ
   wired and provably healthy via `/actuator/health`. No business logic.
2. Request pipeline template: first API endpoint (`GET /api/v1/me`)
   establishing auth, structured logging, metrics, and tracing together -
   OAuth2 Resource Server validating JWTs from Keycloak (dev realm in
   compose), ECS-structured logs with trace correlation, Zipkin tracing,
   Prometheus metrics auto-instrumented on the endpoint. Every future
   endpoint follows this same pattern. See
   [architecture.md](architecture.md).
3. Dashboards: Prometheus + Grafana, provisioned with a starting dashboard
   (request rate, p95 latency, error rate, JVM heap) on top of the metrics
   already exposed. Pulled forward from its original spot in this list
   once there was a real endpoint worth looking at.
4. Rate limiting + access logging: per-IP, pre-auth, Redis-backed rate
   limit (`429` + `Retry-After` past 20 req/10s); one structured log line
   per finished request (method, path, status, duration, calling client).
   Both apply to the whole request pipeline already established in
   increment 2, not just `/api/v1/me`. See
   [architecture.md](architecture.md).
5. User accounts, part 1 (email/password): Keycloak realm configured for
   self-registration with email as username (`keycloak/realm-
   awb-dev.json`). No new Spring code - the resource server already
   accepts any valid JWT regardless of which grant produced it, proven by
   a seeded test user authenticating via Resource Owner Password
   Credentials and reaching `/api/v1/me`. See [architecture.md]
   (architecture.md).

Also done, outside the numbered sequence (not renumbered, so references
to later increments stay stable):

- Consistent error responses: every error - framework, app, 401/403, 429 -
  comes back as RFC 9457 `application/problem+json` (`error/` package).
- CI workflow (`.github/workflows/ci.yml`, `mvnw clean verify`), run
  locally with `act`, green on GitHub since the increment 8 push.

## Next, roughly in order

6. User accounts, part 2 (Google sign-in) - deferred, moved to the
   hardening backlog below. Number kept so later references stay stable.
7. Login and register, as a BFF on the email/password accounts from
   increment 5 (design in [architecture.md](architecture.md), "User
   accounts" and "Deployment"). In steps, each leaving the stack working:
   1. Done: Caddy edge proxy on port 80. One origin, app and Keycloak
      reachable only through it, forwarded headers trusted, Keycloak
      moved under `/auth`.
   2. BFF login/logout, in three parts:
      1. Done: `oauth2Login` on a new `awb-web` client, sessions in
         Redis, RP-initiated logout, CSRF for cookie requests, bearer
         chain kept for machine clients. Token refresh came later
         (part 3).
      2. Done: back-channel logout with a Redis-backed session
         registry, so it works across replicas.
      3. Done: token refresh on browser requests, so Keycloak's SSO
         session stays alive while ours is in use and a revoked one ends
         ours. Fail open, bounded, when Keycloak is unreachable. Tokens
         moved from replica memory into the session first.
   3. Done: React SPA (Vite + TypeScript) in `frontend/`, served by its
      own `web` container behind the edge. Signed-out page with a sign in
      button, signed-in page showing `/api/v1/me`, sign out ending
      Keycloak's session too. Waybill branding, Romanian and
      English. Vite dev server can stand in behind the proxy. CI lints,
      type-checks, builds and audits it. The public URL became one
      setting (`PUBLIC_URL`) so the stack can be used from another
      device.
   4. Self-sign-up with email, then themed pages, in two parts:
      1. Done: Mailpit as a dev mail catcher, email verification and
         password reset on, on Keycloak's stock pages.
      2. Done: Keycloakify login theme in `keycloak/theme`, built into
         the Keycloak image. Sign in and sign up in the SPA's look, the
         other Keycloak pages in the same layout, Romanian by default
         and English. The password is set on the register form again,
         not after confirming the email (see architecture.md). CI lints,
         builds and audits it.
   The stack for the next screens is decided (architecture.md,
   "Frontend").
8. First real vertical slice: Track and Trace, remade as its own service
   with its own data model (not ported from legacy; see
   [architecture.md](architecture.md), "Tracking and domain model").
   Read side only: a lookup over seeded tracking events, package
   `dev.simi.waybill.tracking`. Goes through the same auth/logging/metrics/tracing/rate-limit
   pipeline as `/api/v1/me`, and gets a panel on the dashboard. AWB
   numbers follow UPU S10; anonymous callers can track a package.
   Done: Postgres 18, Flyway and Spring JDBC; the `AwbNumber`
   type with S10; the `V1` schema (`tracking.facility`, `item_number`,
   `item`, `tracking_event`, `ensure_partitions`) and the provisional
   vocabulary enums; the app keeping partitions ready (startup and
   hourly, with a gauge); dev seed data outside the jar; Boot 4.2 and
   springdoc at `/docs`; the public lookup `GET /api/v1/tracking/{number}`;
   rate limits per caller type behind a per-IP flood guard; the Track and
   Trace row on the dashboard. Coarse roles (customer, staff) were planned
   here but nothing uses them yet, so they land with the first endpoint
   that does (backlog, "Security"). See "Open decisions for increment 8"
   below.
9. Actual use of the queue and cache for that slice, not just health
   checks: scan-event ingestion through RabbitMQ (the write side of Track
   and Trace) and a Redis cache for the lookup. Decisions in
   architecture.md, "Ingestion". In steps:
   1. Done: ingestion core, no queue yet. `V2` (`late_event`,
      `device_occurred_at`), `ScanIngestion` writing a batch of scans in
      one transaction: birth events create items, other scans for unknown
      numbers go to `late_event`, deduplicated inserts, the conditional
      status update, the clock-skew clamp. Data access moved to jOOQ with
      generated classes checked against the migrations.
   2. Done: RabbitMQ adapter behind `ScanPublisher`. One scan per
      versioned JSON message, topology declared by the app (quorum
      queues, at-least-once dead-lettering), publisher confirms, a batch
      consumer with manual ack. Unwritable scans parked with a reason for
      manual replay (shovel plugin enabled in compose), outages retried in
      place. Scans that beat their birth scan are adopted when it
      arrives.
   3. Done: write endpoint `POST /api/v1/tracking/events` for machine
      clients with a `tracking:write` scope (client credentials, the dev
      client `awb-integrator-dev`), `202` once the broker confirms. Up to
      1000 scans, all or nothing, facility codes checked up front, event
      ids scoped per client. Request validation and the `errors` list are
      in use. The coarse roles stay deferred.
   4. Bags, in two parts:
      1. Done: `bag`, `bag_item` and `held_bag_scan` (`V3`),
         `BagIngestion`: a closing stores the manifest, a bag scan is
         expanded onto every item in chunks through `ScanIngestion`, one
         that beats its manifest is held and expanded when it arrives.
      2. Done: closings and bag scans on their own queue
         (`tracking.bags.ingest`, one message at a time, parked or retried
         whole) and through the API: `bag` in place of `number` in
         `POST /api/v1/tracking/events`, closings at
         `POST /api/v1/tracking/bags` with a `409` for a used code.
   5. Done: Redis cache in front of the lookup, on its own `allkeys-lru`
      instance (`cache-redis`). Invalidated after the commit, with a
      generation check against stale refills, `ETag`/`304` with
      `Cache-Control: no-cache`, unknown numbers cached 30-60 s, concurrent
      misses coalesced per replica, failing open. The integrators' bulk
      status endpoint (architecture.md, "Lookup") is not part of it.
10. Field-level encryption for sensitive data and proper secret management
    (Vault, KMS, or similar) - once there's real sensitive data to protect.
    Basic auth already landed in increment 2; this is the rest of security.
    Skipped for now (2026-11-27), to be planned properly later:
    nothing stored yet is personal (tracking holds no names, addresses or
    phones), so the encryption design goes with the first slice that
    stores sender/recipient data, and secret management follows the
    hosting choice made in 11. 11 comes next.
11. Deployment: image tagging, a rollout/rollback strategy, CI building
    the Docker image (today it only runs the Maven build and tests).
    Decided (2026-11-27): Linux VMs running compose for now,
    Kubernetes later; a staging and a production environment; images on
    GHCR for now, an internal registry later; every master build tagged
    with its git SHA, a `vX.Y.Z` git tag adds a release tag, staging
    deploys from master on its own, production only by hand. The
    developer PC stands in as the staging host for now. Deploys run from
    a self-hosted GitHub runner (Jenkins later), backups go to another
    host or an NFS share, and the TLS source is decided later. In steps:
    1. Done: CI builds the three images that ship (app, Keycloak with the
       theme, web), tags them by SHA, scans them with Trivy, and pushes
       them to GHCR from master; `release.yml` adds the version tag. The
       app gets the commit through a build argument, for `/actuator/info`.
       New base digests and Keycloak 26.8.2 so the scan starts clean.
    2. Done: the image defaults to the prod profile and dev compose sets it
       back, so a deploy that forgets the profile fails at startup instead
       of running dev values.
    3. Done: production Keycloak. The image is built for `start
       --optimized`, and `keycloak/realm-awb.json` (realm `awb`), applied by
       keycloak-config-cli on each deploy, has no password grant on
       `awb-backend` and no committed secrets (audit S5, S6).
    4. Done: `deploy/compose.yml`, one file for staging and production
       with one env file each outside the repo, no dev tools, the app at
       2 GB with G1, Keycloak with its own database user, and
       keycloak-config-cli (cache off, pinned by digest, client
       credentials) applying the realm on every `up`. TLS is set by
       config for whichever source is picked, untried so far. Staging runs on the developer PC next to dev
       ([deployment.md](deployment.md)).
    5. Done: `deploy/deploy.sh` and `.github/workflows/deploy.yml`.
       Staging deploys every master commit whose CI passed; production
       and rollback are a manual run naming the version. The script
       refuses a checkout that isn't the version's commit, keeps the
       version in the env file and a deploy log beside it, and restarts
       Caddy or RabbitMQ when their mounted files changed. Tried by hand
       against staging (deploy, a Caddyfile change, rollback, a failed
       deploy); the workflow's first run waits for the runner on the
       developer PC. Rollback relies on expand/contract migrations, and
       one across a realm change deletes what the newer realm added.
    6. Backups ([disaster-recovery.md](disaster-recovery.md), plan items
       1 and 2):
       - Done: `deploy/backup.sh` dumps both databases and the roles
         nightly into a restic repository with retention, and
         `deploy/restore-test.sh` restores the latest into a throwaway
         Postgres daily. A restore by hand was run on staging. Staging's
         repository is on the same PC, so "off the host" waits for the
         production NFS share or second host.
       - Done: WAL-G in `awb-postgres` (built from source on Alpine)
         archives WAL at least every minute and takes nightly base
         backups; the restore test also restores the latest base backup
         with the WAL replayed, and `deploy/restore-to.sh` restores the
         live database to a point in time (tried on staging).
    Done (2026-11-28): all six steps, run on staging. What needs a
    production host is in the backlog ("Deployment").
    Before the first production deploy: V1-V3 stop being editable.

Order can change as we learn more; this is a plan, not a commitment.

## Open decisions for increment 8

Decided so far is in [architecture.md](architecture.md) ("Data", "Tracking
and domain model", "Authorization", "API conventions"):

- Migrations: Flyway with plain SQL, keeping a later move to Liquibase
  possible.
- Data access: `JdbcClient`, not JPA. Moved to jOOQ in increment 9 for
  compile-time checked SQL (architecture.md, "Data").
- Postgres 18, for native `uuidv7()` keys.
- Retention: 12 months in Postgres, then archived, and the archive stays
  retrievable for 18 months. Legal sign-off is still
  worth getting.
- Recovery targets: RPO 5 minutes, RTO 1 hour (standby failover), 4 hours
  for a restore from backup. See [disaster-recovery.md](disaster-recovery.md).
- Platform items (Temu and similar) use our number space, so there are no
  foreign S10 numbers to store.
- M40 EMSEVT: not needed now. Events keep a time zone, a facility code and
  a type so it can be added.
- springdoc-openapi: 3.2.1, the latest, on Boot 4.2.0 (done, at `/docs`).
- Rate limit numbers: the current ones stay, in one central config.
- Schema: `item_number`, `item`, `tracking_event` and the supporting
  tables, reviewed at the volume targets (architecture.md, "Schema
  (increment 8)"; numbers in [capacity-estimates.md](capacity-estimates.md)).
- Late events for archived items go to a separate `late_event` table, not
  a dead-letter queue and not by reopening the item.

Still open:

- Legacy codes at cutover: items already labelled with a legacy code when
  the new system takes over still need tracking. Either the public lookup
  accepts the legacy shape and resolves it through the alias table, or
  in-flight items are relabelled. Decided with the migration, not needed
  for increment 8.

- AWB number format: the target is S26, the UPU's newer and longer
  identifier. We need its text (length, character set, check digit, how
  it relates to S10) from the UPU.
  Until then S10 is the working format behind an `AwbNumber` interface,
  and the allocation plan below is provisional.
- Event and status vocabulary: a provisional list is in the code
  (`EventType`, `TrackingStatus`), drawn from the published UPU EMS
  codes. It needs review by domain experts, and
  the M40 text to confirm the UPU codes, before production. Known gap:
  a returned item's sorting scans set it back to in transit, so the
  return direction isn't visible in the status yet.
- AWB number (S10 plan, provisional until the S26 spec): new numbers are decided (flat S10 serials, one sequence
  per indicator, several indicators per service, see architecture.md,
  "AWB number"). Open, for migrating old items only: how legacy codes map
  to items, so migrated items get the right S10 number and an alias for
  their legacy code.

## Hardening backlog (not sequenced yet)

Gaps found during a production-readiness pass over what's committed so
far. Not ordered, not all necessarily worth doing - which of these matter
depends on what increment 8 (first real business slice) turns out to
need. Gaps already called out above or in [architecture.md](architecture.md)
(encryption, DB migrations, deployment automation, Kafka vs. RabbitMQ)
aren't
repeated here.

The cheap, structural items worth doing before increment 8 are done (see
architecture.md for the decisions). Everything left here waits for a real
need.

Audit, 2026-11-10 ([audit-2026-11-10.md](audit-2026-11-10.md), ids in
brackets). Not fixed yet, roughly in the order to do them:
- [S1, S2, S3, W1] Done: infra ports bind `127.0.0.1`, Redis has a
  password, the edge routes only `/auth/realms/awb-dev` and
  `/auth/resources` and the admin console is on `127.0.0.1:8180`. The
  devtools files compose mounts are tracked.
- [C1] 401/403/429 bodies go out as `charset=ISO-8859-1`. Set UTF-8 in
  `ProblemDetailResponses` and test with a non-ASCII detail.
- [S4] Done: brute-force lockout, a password policy, login and admin
  events in the realm (authentication.md, "Realm hardening").
- [C2, C3] Done: the counter is one Lua script and `Retry-After` is the
  time left in the window (`RateLimiter`).
- [C4] The OIDC session registry should store plain strings, not Java
  serialization, and remove in one call.
- [B1, B2] Done except Grafana: Zipkin pinned to 3.6.1, Prometheus on
  v3.16.0, the GitHub Actions pinned by commit SHA. Grafana is still
  11.4.0.
- [C5, C6, C7, B4, B5] Small items, see the audit.
- [B8, B9] Done: mvnw exec bit, Postgres healthcheck over TCP, Keycloak
  start_period 120s.
- Done: Zipkin no longer runs out of heap after a day. A 384 MB heap and
  at most 100000 spans in memory, the oldest dropped.
- [S5, S6] Done: the production realm is its own template with no
  password grant on `awb-backend` and its secrets from the environment
  (increment 11, step 3).

CI/testing:
- Unit tests exist only for the error/rate-limit plumbing. The convention
  for business logic is set (architecture.md, "Testing"); it applies from
  increment 8 on. The JaCoCo threshold is decided after that slice.
- Done: CI scans the built images too, OS packages included (increment
  11, step 1).

Deployment:
- A production host: no VM exists yet. The first production deploy also
  freezes V1-V3, sets up its runner (label `production`) and backup
  timers, and puts both backup repositories on the NFS share or second
  host, the only off-host copy there will be.
- TLS: the source is still to be decided, and none of the three setups
  in [deployment.md](deployment.md) has been tried.
- Staging on the developer PC doesn't come back after a reboot: the
  runner is started by hand, and the backup tasks only run while the
  user is logged in. Its backups are on the same disk.
- Observability for staging and production: nothing collects their
  traces, metrics or logs yet (`deploy/compose.yml` turns trace export
  off). Decide where it runs (the same VM, a shared monitoring host, the
  datacenter's own) before production has real traffic.
- The bootstrap Keycloak admin and config-cli client are replaced by hand
  after an environment's first start ([deployment.md](deployment.md)).
  Worth scripting once there is more than one environment to do it in.
- Nothing alerts when a backup or restore test fails, or when WAL
  archiving does; it comes with the observability above.

API robustness:
- Request validation (`jakarta.validation` on records) is in use since
  the scan endpoint (increment 9), with the `errors` list.
- API versioning policy is written (architecture.md, "API conventions").

Operational readiness:
- No alerting layer - Prometheus and Grafana exist, Alertmanager doesn't.
  `auth.refresh.errors` (app can't reach Keycloak) and
  `tracking.partitions.months.ready` below 2 (events about to have no
  partition) are the first obvious alerts once it does.
- No log aggregation beyond `docker compose logs` - the structured JSON
  logs are ready for Loki/ELK, nothing ships them anywhere yet.
- `/actuator/info` has build-info but no git commit. The image's build
  context (`backend/`) has no `.git`, so this waits for increment 11's CI
  to pass the revision in.
- An exception that escapes the filter chain (e.g. the app failing to
  fetch Keycloak's signing keys) comes back as Boot's default error JSON,
  not `application/problem+json` - the one gap in the "every error" claim
  above.
- Compose infra is dev-mode: Keycloak `start-dev` (on its own Postgres
  database, sharing the app's DB user), default dev logins everywhere, the
  infra ports (Postgres, Redis, RabbitMQ, Zipkin, Prometheus, Grafana,
  Mailpit, the devtools links page) published on loopback only. Mailpit's
  UI has no login, and it holds every verification and password reset
  link. App and Keycloak are only reachable through the edge proxy, which
  serves just the awb-dev realm. Fine locally, not a prod template -
  belongs with increment 11.

Dev tooling:
- The dev tools page on :8000 (`devtools/`) is done: grouped list of
  tools with address, copyable dev logins from `.env`, status per tool
  probed from its own container, Romanian and English, plus read-only
  pgweb (:8081) and redis-commander (:8082) in compose. Checked in a
  browser on desktop and phone widths and from a laptop over Tailscale.
- Developer docs site, first part, done: `docs/site/` (VitePress) serves
  the root README and `docs/` on :8083, linked from the dev tools page,
  and CI builds it as the link check. New guides: overview (moved out of
  architecture.md), local development, backend, API reference, login and
  sessions, frontend, infrastructure, observability, testing. Next: keep
  them current with each increment. springdoc's generated reference is
  at `/docs`; api.md keeps what it can't generate.

Scalability:
- Two `app` replicas only checked by hand once (step 7.2b: login on one,
  Keycloak's back-channel logout handled by the other). No load test, and
  nothing in CI runs more than one.
- No connection pool sizing decisions written down (HikariCP, Lettuce,
  RabbitMQ channel cache) - all framework defaults right now. PgBouncer
  in front of Postgres is decided for production (architecture.md,
  "Data"); the numbers come from the load test, run at 2x the peak day in
  "Volume targets".
- Postgres hot standby, which the 5-minute RPO needs anyway.
- Integrator bulk status endpoint before platform-scale polling arrives;
  webhooks only once a client asks (architecture.md, "Lookup").
- Redis and RabbitMQ are both single-instance, no cluster/HA story.
- Rate limit tiers are built: anonymous callers keyed per IP, signed-in
  users per subject, integrators per machine client. The numbers need a
  load test.

Disaster recovery:
- Written down in [disaster-recovery.md](disaster-recovery.md): what is
  backed up, what is allowed to be lost, and the targets still to be set.
  Nothing is automated yet.

User accounts:
- Staff organization tree: central administration, branch (a group of
  counties), county, office manager, office worker. Authorization is a
  role plus a scope node in that tree, so an office manager's role only
  applies inside their office. Needs its own design increment; the coarse
  roles must not block it.
- Customer types: natural person (the default at self-sign-up) and legal
  entity (needs its own onboarding, e.g. company registration number
  check). Ties into company accounts below.
- Migration from the legacy system: a one-off, repeatable, verifiable
  import, not a runtime dependency. Not scheduled. Schemas keep
  provenance (legacy id) columns so it stays possible.
- Company accounts: a master account inviting its children, and
  internal staff invites grouped by company structure or region, through
  Keycloak Organizations and organization groups. Inherited properties
  (e.g. sender address) live in Postgres. Waits for the first business
  slice (increment 8), which gives those properties a home.
- MFA: Keycloak supports it out of the box once the themed pages exist.
  Turn it on when there's a policy for who needs it.
- Google sign-in + account linking (was increment 6). Deferred: the
  customers are mostly companies using plain email/password accounts,
  often several per company, so it isn't needed yet. Still needs a real
  Google OAuth Client ID/Secret when it comes back. Plan in
  [architecture.md](architecture.md), "User accounts".

Security:
- No HTTPS/TLS anywhere, including Keycloak - fine for local dev, not
  beyond it.
- No CORS policy, and none needed while the SPA, API and Keycloak share
  the proxy's one origin (increment 7).
- No HSTS (moot until TLS exists). The SPA has a `default-src 'self'`
  CSP from its `web` container; the API's JSON responses have Spring
  Security's defaults (X-Content-Type-Options, X-Frame-Options,
  Cache-Control) but no CSP of their own.
- The stack answers to one name at a time (`PUBLIC_URL`, see
  architecture.md). Fine for one developer on localhost or a Tailscale
  address; a shared environment wants a real hostname with TLS.
- Authorization is designed (architecture.md, "Authorization") but not
  built - any authenticated subject reaches every endpoint, no mapping of
  Keycloak roles to authorities. The coarse roles (customer, staff) come
  with the first endpoint that needs them, a staff tool or an owner's
  richer view of their own items, so a real use shapes them. Adding them
  to the realm file needs the live dev realm changed through the admin
  API too: import skips an existing realm.
- `/api/v1/me` echoes every JWT claim - fine as a diagnostic, trim before
  real users.

Data layer:
- The tracking tables exist (`V1` to `V3`) and are partitioned by month,
  kept ahead by the app. Retention and archiving are designed
  (architecture.md, "Event storage and retention") but not built. Backup and
  point-in-time recovery are planned in
  [disaster-recovery.md](disaster-recovery.md).

Structure:
- Infrastructure stays in `security`, `error`, `logging`; business code is
  package-by-feature (e.g. `dev.simi.waybill.tracking`), decided. The existing
  `api` package (just `/api/v1/me`) moves into a feature package when
  `/me` gets its response record.
