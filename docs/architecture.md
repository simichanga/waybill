# Architecture decisions

Running log of what's been decided and why. Update this when a decision is
made or revisited, not just when a phase finishes.

See also: [roadmap.md](roadmap.md) for what's done and what's next, root
[README.md](../README.md) for how to run the project.

## Scope of this document

This covers the backend and the SPA in front of it. See "Frontend"
below for what's decided there and what's still open.

## Overview for new developers

Moved to [overview.md](overview.md): the pieces, one request start to
finish, the ideas worth knowing, and the Romanian terms used in this file.
Read it first. The rest of this file is the decision log and assumes that
picture.

## Language and framework

- Java 25 (current LTS). Spring Boot 4.2.0, the latest release, generated
  from start.spring.io rather than hand-pinned, so the dependency
  versions it manages are internally consistent. Moved from 4.1 for
  springdoc 3.2.1, which is built on 4.2; patch releases are picked up as
  they come.
- Maven, using the Maven wrapper (mvnw) committed to the repo. No local
  Maven install required.

## Data

- PostgreSQL. Nothing connects to the legacy system's databases, now or
  later at runtime. The old data gets migrated once (see the roadmap's
  backlog) and the new system owns its data and its schema. Schemas keep a
  legacy-id column where a migrated row has one, so the import stays
  verifiable.
- Schema, table, column and API field names are English and describe the
  domain as it is, not as the legacy tables happened to name it.
- Data access is jOOQ (open source edition, Apache 2.0), not JPA, for
  control over batched and partitioned writes at the volume targets while
  the compiler checks every table, column and type. Its classes are
  generated from the schema the migrations build and committed under
  `backend/src/generated`: the image build compiles inside Docker and
  can't start a database. `JooqCodegenTests` regenerates them against the
  test database and fails the build when they differ, so a migration
  without regenerated classes doesn't pass. Monthly partitions are left
  out of the generated code, since they change with the calendar; queries
  go through the parent tables. Catalog and maintenance queries
  (`PartitionMaintenance`) stay plain SQL through `JdbcClient`, since
  jOOQ has no generated types for them. `ddl-auto` stays `none`.
- Batched writes bind one array per column and unnest them in SQL
  (`Unnest`), so a statement is the same at any batch size and is
  planned once, where a multi-row `VALUES` would be a new statement for
  every size.
- Schema changes go through Flyway with plain SQL migrations (Apache 2.0).
  A later move to Liquibase stays possible, so migrations stay plain
  versioned SQL with no Flyway-specific Java callbacks. Liquibase 5.0 is
  under the Functional Source License, which is why it is not the default.
- Migrations are `V<n>__<what>.sql` in `db/migration`, forward only.
  Until the first production deploy `V1` may still be edited; an edit
  makes Flyway fail on a dev database that already ran it (checksum), and
  the reset is in [backend.md](backend.md). `clean` stays disabled.
- Dev seed data is repeatable `R__` scripts in `backend/src/dev/db/seed`,
  outside the jar: compose mounts the folder and adds it to
  `SPRING_FLYWAY_LOCATIONS`, and so do the tests. A production image
  can't load it whatever its profile, which a dev-only location inside
  the jar would only promise. Repeatable, because versioned seeds would
  share the version sequence with real migrations; idempotent, because
  Flyway reruns them whenever they change.
- Each feature has its own Postgres schema (`tracking`), queries name it,
  and Flyway's history table stays in `public`. Per-feature grants and a
  later split into a separate service stay easy.
- Postgres 18: native `uuidv7()` gives time-ordered keys that don't
  scatter inserts across the index the way random UUIDs do at billions of
  rows, and its async I/O helps the partitioned event table. The
  alternative was `bigint` identity keys. The move from 17 came before
  any app data existed; the next major is a `pg_upgrade`.
- In production, a hot standby (needed anyway for the 5-minute RPO in
  [disaster-recovery.md](disaster-recovery.md)) and PgBouncer in front,
  since HikariCP's 10 connections per replica pass Postgres's default 100
  after a handful of replicas. The standby can serve public lookups if
  the cache isn't enough, except the reads that refill the cache (see
  "Lookup").

## Cache

- Two Redis instances. The first holds browser sessions, the OIDC
  session registry and the rate limit counters (see "Statelessness" and
  "Security"); it must never evict, so it has no eviction policy. The
  second is only the lookup cache: `allkeys-lru`, no persistence, nothing
  in it that Postgres can't rebuild. One shared instance would mean
  either sessions evicted under cache pressure or a cache that fills
  memory and then refuses writes.
- The app's connection to the cache Redis is built in the tracking
  package, not declared as a `RedisConnectionFactory` bean: one would make
  Boot drop its own, and sessions would move to the cache instance. It
  rejects commands while disconnected instead of queueing them, so a dead
  cache costs a request nothing once the connection has dropped.
- What is cached is the `GET /api/v1/tracking/{number}` response JSON per
  normalized number (`tracking:lookup:<code>`), or a marker for "no such
  item". Found entries live 5 minutes, unknown ones 30-60 s at random.
  Invalidation keeps them current; the TTLs only bound an invalidation
  that got lost.
- `ScanIngestion` invalidates the numbers whose timeline changed, births
  included, once its transaction commits, so the queue consumers, the API
  and bag expansion all get it from the one place that writes events. One
  Lua script per batch, since a bag chunk changes up to 1000 numbers. A
  failed invalidation is logged and counted but never fails the batch,
  which has already committed.
- The stale refill: a miss reads Postgres, a scan commits and invalidates,
  then the miss writes the old view back for a whole TTL. Each number has
  a generation counter that invalidation bumps before it deletes; a fill
  reads the generation along with the miss and writes only if it is
  unchanged (a compare-and-set in Lua). The counter only has to outlive a
  fill in flight, so it expires after a minute, and a fill slower than
  half that isn't written.
- Concurrent misses for a number are coalesced per replica: one load, the
  rest wait for it. N replicas cost at most N queries per number. A Redis
  lock across replicas would add a round trip and a lock to lose for
  little gain.
- Fails open, like the rate limiter: Redis errors and timeouts (500 ms)
  fall through to Postgres, counted in `tracking.lookup.cache.errors`.
  Never a 5xx because of the cache. Hits, misses, coalesced waits and
  skipped fills are the other `tracking.lookup.cache*` meters.
- The scripts touch several keys, so the cache Redis is a single node
  (with a replica for failover at most), not Redis Cluster.
- Keys are per number. Migrated items will carry legacy codes too
  (`item_number`), and a scan invalidates only the number it came in
  under, so a lookup by the other one stays stale for a TTL. Fine until
  the migration; then invalidate every number of the item.

## Queue

- RabbitMQ via Spring AMQP, for now. The plan is to start simple and
  possibly move to Kafka later once there's an actual need for replay,
  partitioned ordering, or multiple independent consumer groups.
- Code that publishes goes through an app-owned interface
  (`ScanPublisher`), not Spring AMQP types. That doesn't make a Kafka
  migration free - delivery, ordering, and replay semantics genuinely
  differ between the two - but it keeps the blast radius of that migration
  to the adapter (`RabbitScanPublisher`, `RabbitScanConsumer`,
  `RabbitBagConsumer`, `ScanQueueConfig`) instead of every call site.
- Scans (increment 9, decided): one scan per message, JSON,
  the version in the AMQP `type` property (`tracking.scan.v1`). A change
  old consumers can't read is a new type, consumed next to the old one
  until no producer sends it. Per message, so ack and dead-lettering work
  per scan; at the peak rate in "Volume targets" that is well within one
  node. Enums travel by name, the `smallint` codes being a storage detail.
- The app declares the topology at startup, so it lives in the repo next
  to its code: exchange `tracking.scans` to the quorum queue
  `tracking.scans.ingest`, which dead-letters at least once to
  `tracking.scans.dead` (also a quorum queue). A queue's arguments can't
  change once it exists, so changing one means a new queue name or
  deleting the empty old one. The app user needs configure permission on
  those names and the bag queue's (below), all under `tracking.`.
- Publishing waits for the broker's confirm on every message, and
  messages are persistent and mandatory, so a scan is either durably
  queued or the publisher gets an exception and retries (ingestion drops
  the copies). All of a batch is sent before any confirm is awaited.
- The consumer takes batches (500 scans or 200 ms) with manual ack and
  acks only after the transaction commits. A scan that can never be
  written as sent (malformed, unknown facility, refused by the database
  such as a month with no partition) is parked on `tracking.scans.dead`
  with the reason in `x-awb-park-reason` and a detail header, and counted
  in `tracking.ingest.parked`. Nothing retries it on its own: someone
  fixes the cause and moves it back (the shovel's "Move messages" on the
  queue page). Chosen over delayed retry queues, which add topology for
  causes that rarely clear by themselves. If a batch fails on one such
  scan, its scans are written one by one so the rest go in. Any other
  failure (database or broker away) retries the batch in place with
  backoff up to 30 s, holding it unacked, so an outage doesn't run up the
  queue's delivery limit and park everything: since RabbitMQ 4.3 a
  requeue (`basic.nack`, as on shutdown mid-retry) and the consumer
  timeout don't count toward the limit, only a lost connection does. So
  the delivery limit (10) is the backstop for a scan that kills its
  consumer, and the broker must stay on 4.3 or later. Only a database
  refusal of the data (`DataIntegrityViolationException`) counts as the
  scan's fault; anything else retries forever, which is right for an
  outage but also catches bugs, so `tracking.ingest.batch.retries`
  rising is the signal a consumer is stuck.
- Bag closings (`tracking.bag.closing.v1`, the whole manifest in one
  message) and bag scans (`tracking.bag.scan.v1`) go to their own quorum
  queue, `tracking.bags.ingest`, routed by key `bag` on the same exchange.
  One bag can stand for thousands of item writes, too heavy to share a
  scan batch, so the bag consumer takes one message at a time (prefetch
  1, `bag-concurrency` consumers per replica, 1 by default). It has its
  own dead queue, `tracking.bags.dead`, so moving parked messages back
  never mixes bags into the scan queue. Expansion happens in the
  consumer; the item scans never go back on a queue.
- A bag message is parked or retried whole, never item by item, by the
  scan consumer's rules: malformed (a birth type on a bag scan
  included), unknown facility and a database refusal park it, anything
  else retries in place. A closing under a code another closing already
  used is parked as `bag-conflict`, and a scan of a bag another client
  closed as `not-bag-owner`. Retrying or replaying is safe since
  every chunk dedups per item. If the database ever refuses a held scan
  while a closing drains it, the scan stays held and the closing stands:
  parking the closing would fail the same way on every replay. Not
  expected in practice, since events go in their item's month.

## Statelessness

- Browser logins (increment 7) bring HTTP sessions, stored in Redis
  through Spring Session, never in process memory. Any app instance can
  serve any request, so the app still scales horizontally without sticky
  sessions. Machine clients stay sessionless (bearer JWT).
- Tradeoff: Redis becomes required for logged-in browser traffic. The
  rate limiter fails open when Redis is down, but sessions can't, so a
  Redis outage logs browser users out. Accepted for now; Redis HA is on
  the backlog.

## Observability

- Micrometer + Actuator are wired (`/actuator/health`,
  `/actuator/prometheus`) because they're nearly free and every later
  increment benefits from having them from day one. Any new endpoint gets
  request-latency metrics automatically, no extra code.
- Actuator runs on port 9000 (`management.server.port`), unpublished, so
  only the compose network reaches it. On 8080 it's a plain 401. Health
  shows UP/DOWN per component, no details (`show-details: never`):
  nothing reading health needs versions or disk paths, and
  `when-authorized` would need roles that don't exist yet.
- `management.endpoint.health.probes.enabled: true` splits health into
  `/actuator/health/liveness` and `/actuator/health/readiness`. Doesn't
  change anything with `docker compose` (nothing reads them yet), but
  whatever actually orchestrates this later - Kubernetes or otherwise -
  needs "restart me" and "stop sending traffic" to be different signals,
  not the one combined health check this started with.
- Readiness is `readinessState` only, no Redis or Postgres. Every
  replica shares them, so one blip would mark all instances unready at
  once - a full outage, and for Redis it would undo the fail-open above.
  Liveness has no dependencies either. Overall `/actuator/health` still
  includes them and goes 503 when one is down, so restarts and traffic
  decisions should use the probe paths, not the overall one. Revisit
  Postgres once a real slice can't work without it.
- `server.shutdown: graceful` so Tomcat finishes in-flight requests
  instead of dropping them when the process is told to stop. Matters for
  the same reason as above: a redeploy or a scale-down shouldn't cut
  requests off mid-flight.
- Structured logging is on by default (Boot's built-in
  `logging.structured.format.console: ecs` - no extra dependency). Every
  log line is JSON; once a request has a trace, `traceId`/`spanId` are in
  every line logged during it, including from library code.
- Distributed tracing: Micrometer Tracing with the Brave bridge, exporting
  to Zipkin (`zipkin` service in `docker-compose.yml`, UI on
  `localhost:9411`). Dev samples 100% (`management.tracing.sampling.
  probability: 1.0`), since traffic is near zero. The prod profile sets
  0.1, Boot's own default; tune it once there's real load.
- Prometheus scrapes `app:9000/actuator/prometheus` (`prometheus` service,
  `prometheus/prometheus.yml`, UI on `localhost:9090`). Grafana
  (`localhost:3001` - not Grafana's default 3000, see below) has it
  provisioned as the default datasource
  (`grafana/provisioning/datasources/`) plus one starting dashboard
  (`grafana/dashboards/awb-backend.json`): request rate, p95 latency,
  4xx/5xx error rate, JVM heap, and a Track and Trace row (lookups by
  status, p95/p99, the share of 404s, rate-limit rejections, partition
  months ready). `management.metrics.distribution.
  percentiles-histogram.http.server.requests: true` is what makes the p95
  panel possible - without it there's only averages (sum/count), no
  histogram buckets to compute a percentile from.
- Grafana is published on **3001**, not its default 3000: port 3000 was
  already bound by something else on the dev machine (another local dev
  server), and Docker Desktop on Windows didn't error on the conflict - it
  silently lost the bind race, so requests to `localhost:3000` reached the
  other process instead of Grafana. If this ever recurs on a different
  host, check `netstat`/`Get-NetTCPConnection` for the port before
  assuming the container itself is broken.
- A 401 from Spring Security happens before route-matching, so rejected
  requests show up in metrics with `uri="UNKNOWN"`, not the actual path
  they hit. Expected, not a bug - the error-rate panel reflects this.

## Security

- Auth is real, not deferred: `/api/v1/**` requires a valid JWT or a
  browser login session (see "User accounts"). JWTs are validated
  as an OAuth2 Resource Server (`spring-boot-starter-security-oauth2-
  resource-server`). `/actuator/health`, `/actuator/info`, and
  `/actuator/prometheus` stay open - health checks and scrapers can't carry
  a bearer token. Boot runs the same filter chain on the management port,
  so these use `EndpointRequest`, which only matches there - the same
  paths on 8080 get no exemption. See `backend/.../security/SecurityConfig.java`.
- The issuer is Keycloak, running in `docker-compose.yml` with a dev-only
  realm imported from `keycloak/realm-awb-dev.json` (client `awb-backend` /
  `awb-backend-dev-secret` plus a test-only `other-client` - not real
  secrets, throwaway dev data committed on purpose). Staging and
  production use `keycloak/realm-awb.json` instead (realm `awb`, see
  "Production realm" below). Swapping to a real
  IdP later means changing `KEYCLOAK_ISSUER_URI` and
  `KEYCLOAK_INTERNAL_URI` (every Keycloak URL in `application.yml`
  derives from these two), the login client, and `jwt.audiences` if the
  IdP names this API differently.
- Keycloak's public URL is `$PUBLIC_URL/auth` (`KC_HOSTNAME`, behind the
  edge proxy, see Deployment). That pins the token `iss` claim and every
  link Keycloak renders, whichever address reached it. Without it,
  Keycloak derives the issuer from the request's Host header and a token
  fetched through another address is silently rejected.
- `PUBLIC_URL` (default `http://localhost`, set in `.env`) is the one
  name the stack answers to. Keycloak's hostname, the app's expected
  issuer and the realm's `awb-web` redirect URIs all follow it (the
  realm file uses `${PUBLIC_URL:http://localhost}`, resolved at import).
  One name rather than several, because the issuer can only be one URL;
  reaching the stack from another device means switching it to that
  device-reachable address (LAN or Tailscale) and using it everywhere.
  Changing it needs the realm reset (README), so it gets re-imported.
- The app can't reach that public URL from inside its container
  (`localhost` there is the app itself). So `issuer-uri` is the public
  URL, used only to check `iss`, and `jwk-set-uri` fetches the signing
  keys from `keycloak:8080` on the compose network. With `jwk-set-uri`
  set, Boot skips the discovery call and still adds the issuer validator.
- Tokens must carry `aud: awb-backend` (`jwt.audiences`), not just the
  right issuer, so a token Keycloak minted for some other client in the
  realm is rejected. The realm adds that audience with an audience mapper
  on `awb-backend`. The login client `awb-web` has no such mapper on
  purpose: its tokens stay in the server-side session and are never
  presented as bearer tokens. `other-client` in the realm exists only so
  tests can prove the rejection.
- 401/403 responses carry the RFC 6750 `WWW-Authenticate: Bearer ...`
  header from Spring's own handlers, with our problem+json body on top.
  Spring Security 7 also adds `resource_metadata`, pointing at the RFC
  9728 document it serves at `/.well-known/oauth-protected-resource`.
  That document lists the Keycloak issuer under `authorization_servers`
  and sets `tls_client_certificate_bound_access_tokens` to false. Spring's
  default listed no authorization server and claimed mTLS-bound tokens,
  which Keycloak doesn't issue here. Turning it off isn't an option:
  Spring has no switch for it, and the 401 header would still point
  there.
- Two filter chains (`security/SecurityConfig.java`):
  - Browser chain: login paths (`/oauth2/**`, `/login/oauth2/**`,
    `/logout`) and requests carrying the `SESSION` cookie, unless they
    also carry a bearer token. `oauth2Login`, Redis session, CSRF.
  - Bearer chain: everything else, `SessionCreationPolicy.STATELESS` as
    before. Anonymous traffic, scrapers and machine clients never create
    a session, and a bearer token always wins over a stray cookie.
  - Both use the same 401/403 problem+json handlers and the same rate
    limit and access log filters. A browser 401 doesn't redirect to
    login; the SPA starts login itself, and the request cache is off so
    a 401 can't create a session either.
- Rate limiting in two stages, both fixed-window counters in Redis (one
  Lua script increments and sets the expiry atomically, and repairs a key
  that lost its TTL), so a limit holds across replicas:
  - Before authentication, per source IP (`RateLimitFilter`): a flood
    guard, so a flood, garbage bearer tokens included, never pays for JWT
    validation. Set above the per-caller limits, since many callers share
    an address (mobile carriers, offices). `/docs` has its own looser
    bucket instead: one Swagger UI load is about 11 requests.
  - After authentication, per caller (`CallerRateLimitFilter`, before
    authorization so anonymous floods on protected routes count too): an
    anonymous caller per IP, a person per subject, an integrator per
    client id (Keycloak puts `client_id` only in client-credentials
    tokens).
  Dev numbers (`app.rate-limit` in `application.yml`): 10 s windows,
  flood 200, docs 100, anonymous, user and integrator 20 each; arbitrary
  until a load test. Past a limit: `429` with `Retry-After`, the seconds
  left in the window. `ratelimit.rejected` counts rejections per bucket.
  Actuator on the management port is exempt - health checks and scrapers
  shouldn't compete with API traffic for the same budget. So is
  back-channel logout, see "User accounts".
- The rate limiter fails open: if Redis is down, requests go through
  (auth still applies), logged and counted in `ratelimit.redis.errors`.
  Failing closed would turn a Redis outage into an API outage. Redis
  timeouts are 500ms instead of Lettuce's 60s default, so an outage costs
  each request about 500ms rather than a stall. A circuit breaker would
  remove that too; not worth it yet.
  - Known gap: `INCR` then `EXPIRE` is two Redis calls, not one atomic
    one. A process crash between them could leave a key with no TTL. A Lua
    script or a library (Bucket4j) would close this; not worth it yet for
    this counter.
  - Keyed by `request.getRemoteAddr()`, which behind the proxy is the
    client address from `X-Forwarded-For` (see Deployment, edge).
- Field-level encryption and proper secret management (Vault, KMS, or
  similar) are still deferred until there's actual sensitive data to
  protect - auth existing doesn't mean there's data worth encrypting yet.
  Don't build encryption for data that doesn't exist yet.

## Error handling

- Every error response - framework-level (404, 405, bad request body),
  app-thrown exceptions, auth failures, and rate-limit rejections - comes
  back as RFC 9457 `application/problem+json`, not whatever shape the
  thing that failed happened to produce. One consistent shape for a future
  frontend to parse, instead of four different ones.
- `error/GlobalExceptionHandler` extends Spring's
  `ResponseEntityExceptionHandler` rather than starting from a blank
  `@ControllerAdvice`, so the exceptions a growing API runs into on its
  own - a request body that fails `@Valid`, a path variable that won't
  parse, the wrong HTTP method, a controller throwing
  `ResponseStatusException` for a 404/409/whatever, a route that was never
  mapped - already come back with the right status and a `ProblemDetail`
  body, no handler written per case. `spring.mvc.problemdetails.enabled:
  true` is what makes that base class actually fill in a body instead of
  leaving it empty. Our own code on top of it only covers what that base
  class doesn't: Spring Security's own exceptions (see below), a
  catch-all for anything truly unplanned - a real bug, not a bad request -
  which logs the real exception server-side but never echoes its message
  back to the caller, and 404s.
- Every 404 has one body ("Nothing was found at this address."), from an
  unmapped route (`NoResourceFoundException`), an unknown springdoc group,
  or a feature throwing `error.NotFoundException`. Spring's own detail names the static
  resource it looked for, which would tell an unknown tracking number
  apart from a wrong path.
- `SecurityConfig`'s 401 (`authenticationEntryPoint`) and 403
  (`accessDeniedHandler`), and `RateLimitFilter`'s 429, all run as servlet
  filters outside Spring MVC, so they can't just return a `ProblemDetail`
  for a message converter to serialize - they write the response body
  directly. `error/ProblemDetailResponses.write()` is the one place that
  happens, so the three filter-level cases and the controller-level case
  produce the same JSON shape.
- The container's error dispatch (`DispatcherType.ERROR`) is permitted
  without a token. Otherwise an exception escaping the filters, such as
  the JWT decoder failing to reach Keycloak, gets re-authenticated on
  `/error` and leaves as a 401, telling the client its token is bad when
  the server is. A direct `GET /error` is a normal request and still
  needs auth.
- `GlobalExceptionHandler`'s catch-all explicitly rethrows
  `AccessDeniedException`/`AuthenticationException` instead of handling
  them: a bare `@ExceptionHandler(Exception.class)` would otherwise
  intercept those before Spring Security's own `ExceptionTranslationFilter`
  gets a chance to, turning a would-be 401/403 into a 500. Doesn't matter
  yet (nothing uses method security like `@PreAuthorize`), but will the
  moment something does.
- Every `ProblemDetail` body, filter-level or controller-level, carries an
  `instance` set to the request path. Not useful with one endpoint; once
  there are a dozen, it's the difference between a bug report that says
  "got a 500" and one that says which endpoint produced it.

## User accounts

- Keycloak owns user identity, not a custom table in our own Postgres
  schema. The app is already an OAuth2 resource server trusting Keycloak as
  issuer (see above); building a second, parallel user store with our own
  password hashing would duplicate what Keycloak already does and make us
  liable for storing credentials ourselves for no reason. "User account
  backend" in this project means Keycloak realm configuration, not new
  Spring entities - the resource-server side needs zero code changes,
  because it never cared whether a JWT's subject was a service account or
  a real person.
- `keycloak/realm-awb-dev.json` now has self-registration on
  (`registrationAllowed`, `registrationEmailAsUsername` - email is the
  username, there's no separate username field). `verifyEmail` and
  password reset are on.
- Email goes through the realm's `smtpServer`. In compose that is
  Mailpit, a mail catcher: nothing leaves the machine, messages show up
  in its web UI on port 8025. A real relay is a realm setting, not code.
- The password is on the register form. With `verifyEmail` on, Keycloak
  26 by default leaves it off and asks for it after the address is
  confirmed. That left a dead end: confirm, then lose the password page
  (closed tab, link clicked twice) and the account is confirmed with no
  password; signing in just says the password is wrong. So the realm
  uses its own registration flow (`awb registration`, a copy of the
  built-in one) with `always_set_password_on_register_form` on. Keycloak
  still won't let an unconfirmed address sign in. The option is
  deprecated; if it goes, the fallback is a hint on the sign-in page.
- The self-registration form is an HTML page Keycloak serves
  (`/auth/realms/awb-dev/login-actions/registration`, reached via the
  login page's "Register" link), not a REST endpoint. The realm flag that turns it on
  (`registrationAllowed`) stays on. Increment 7 themes this page and makes
  it the public sign-up (see the BFF bullets below). A seeded test user
  (credentials embedded directly
  in `realm-awb-dev.json`) stands in for "a real user exists" in
  `WaybillApplicationTests`, so there's no need to drive that form at
  all for backend verification.
- Login (increment 7) is a backend-for-frontend (BFF) using the
  authorization code flow with PKCE (Spring `oauth2Login`, confidential
  client `awb-web`, separate from the machine/test client `awb-backend`):
  - Tokens stay server-side in the Redis-backed session. The browser only
    holds the `SESSION` cookie: HttpOnly, SameSite=Lax, and Secure once
    there is TLS (Spring Session only sets it on HTTPS requests). No
    token is ever reachable from JavaScript.
    Boot's default would keep the access and refresh tokens in one
    replica's memory, never evicted, so `LoginClientConfig` stores them in
    the session instead (`HttpSessionOAuth2AuthorizedClientRepository`).
  - Browser requests authenticate on the session's ID token
    (`OidcUser`), not the access token. The session's own timeout (30
    minutes idle) is the login lifetime, capped by Keycloak's (below).
  - Token refresh (`security/TokenRefreshFilter.java`): on a browser
    request whose access token is about to expire, the app refreshes it
    with Keycloak, and Spring swaps the refreshed ID token into the
    session. It's invisible to the user, and does two jobs:
    - It keeps Keycloak's SSO session alive while ours is in use. Only
      a refresh or a login does that, so without it Keycloak's session
      idled out after 30 minutes and back-channel logout stopped
      reaching ours.
    - A refused refresh (`invalid_grant`) means Keycloak's session is
      gone, so ours ends too. This catches a revocation even if the
      back-channel call never arrived.

    Cost is one Keycloak call per active user per token lifetime. Idle
    users cost nothing. Keycloak's sizing guide budgets roughly 120
    refreshes/s per vCPU, so even 100k concurrent users on 10-minute
    tokens (~170/s) needs only a few vCPUs. The `user-info-uri` is left
    out on purpose: Keycloak's ID token already carries the profile and
    email claims, and Spring would otherwise call userinfo on every login
    and refresh, doubling that.

    Timeouts, set together in the realm:

    | Setting | Value | Why |
    |---|---|---|
    | `awb-web` access token | 10 min | How often an active user refreshes |
    | Our session idle | 30 min | Spring Session default |
    | Keycloak SSO idle | 40 min | Above ours plus one token lifetime, so Keycloak never idles out first |
    | Keycloak SSO max | 10h | Refresh fails after it: the hard cap on any login |

    A worker who keeps using the app is never prompted during a shift.
    After 30-40 minutes away the SPA's login bounces through Keycloak
    without a password; after longer, the password is needed again.

    Failure handling is fail open, but bounded. Only `invalid_grant` ends
    the session. Timeouts, 5xx and bad responses mean Keycloak is
    unreachable, not that the user was revoked, so the session lives on
    for 30 minutes past the token's expiry
    (`app.login.refresh-failure-grace`). Logging everyone out on a Keycloak blip would also send
    them all to the login page at once, which costs Keycloak far more
    than refreshes do. During an outage nobody can revoke anything
    anyway, since the admin console is Keycloak. Failures are counted in
    `auth.refresh.errors`. The token client has short timeouts (2s
    connect, 3s read), since Spring's default has none, and after a
    failure each replica waits 10s before trying again, so a hung
    Keycloak stalls one request at a time, not all of them.
    One known hole: if checking the refreshed ID token fails because the
    signing keys can't be fetched (a key rotation during an outage), the
    request gets a 401 instead of the grace. Rare, since the keys are
    cached, and logging in again fixes it. A real mismatch in that check
    (`sub`, `iss`) should end the session, so the catch stays narrow.

    Refresh token rotation (`revokeRefreshToken`) stays off. With it on,
    two parallel requests refreshing at once would race, and the loser's
    already-used token would log the user out by mistake. Off, both
    refreshes succeed and the last write to the session wins.
  - Logout ends the session and Keycloak's SSO session (OIDC RP-initiated
    logout, `POST /logout` redirects to Keycloak's end-session endpoint).
  - Back-channel logout lets Keycloak end our sessions too (an admin
    signs a user out or disables them). Keycloak POSTs a signed logout
    token to `/logout/connect/back-channel/keycloak` on `app:8080`, and
    Spring Security validates it (`oidcLogout`). Two pieces replace
    Spring's defaults, which assume one instance and the servlet session:
    - `security/RedisOidcSessionRegistry.java` maps Keycloak's session
      id (the `sid` claim) to our Spring Session ids in Redis, so the
      replica Keycloak calls finds sessions created on any other.
      Spring's `InMemoryOidcSessionRegistry` only sees its own replica.
      Entries expire after Keycloak's SSO Session Max (10h), when
      Keycloak has nothing left to log out. Spring Session's
      repository publishes no destroy events, so the TTL is the only cleanup.
    - The logout handler deletes those sessions from the session
      repository. Spring's own replays the request with a `JSESSIONID`
      cookie, which Spring Session doesn't use.

    The realm requires `sid` in logout tokens, so the registry doesn't
    look up by subject. The path is not routed by Caddy and is exempt
    from the per-IP rate limit, since every call comes from Keycloak's one
    address.

    Back-channel logout relies on Keycloak's session outliving ours,
    which token refresh above makes sure of.
  - CSRF protection comes back for cookie-authenticated requests, using
    Spring's SPA support (`XSRF-TOKEN` cookie, `X-XSRF-TOKEN` header).
  - The client registration has no `issuer-uri`, because Boot would run
    discovery against it and the app can't reach the public URL. Without
    it Spring skips the ID token's `iss` check, never sends the user to
    Keycloak's end-session endpoint, and only uses PKCE for public
    clients. `security/LoginClientConfig.java` adds the issuer, the
    end-session endpoint and PKCE back to the registration Boot builds.
  - Login lands on `/`, a failed login on `/?login_error`, both handled
    by the SPA. Spring's own `/login` page isn't used.
  - The realm enforces PKCE (S256) on `awb-web`, allows only the
    `$PUBLIC_URL/...` redirect and post-logout URIs, and has front-
    channel logout off.
- This replaces the earlier "Keycloak's pages are never user-facing"
  decision. The password grant was the only way to keep them hidden, and
  OAuth 2.1 deprecates it, Spring Security 7 no longer supports it, and
  it bypasses Keycloak's MFA, email verification and password reset,
  all of which are wanted. Instead, Keycloak's login, register and reset
  pages are a custom theme that looks like our app. Keycloakify lets that
  theme be written in React, so it can be redone later alongside the
  rest of the frontend. The account console stays unused.
- The theme (`keycloak/theme`, Keycloakify 11) is its own small Vite
  package, not part of `frontend/`. It ships inside the Keycloak image
  (`keycloak/Dockerfile` builds the jar and drops it into Keycloak's
  providers), so it follows Keycloak's release cycle the way the SPA
  follows the `web` container's. The price is a copied mark and a
  repeated set of tokens and strings, kept in step by hand.
  - Sign in and sign up are our own markup, from the approved design.
    Every other page (verify email, choose and reset password, info,
    errors) is Keycloakify's stock markup inside our layout, styled
    through a class map, without Keycloak's CSS.
  - Register has fixed fields (first name, last name, email) rather than
    Keycloakify's user-profile renderer. A new profile attribute means
    editing the page.
  - Romanian is the realm default, English the alternative
    (`supportedLocales`). Keycloakify ships no Romanian, so
    `messages_ro.ts` is generated from Keycloak's own translation. That
    one uses the informal "tu"; the keys on the main pages are overridden
    with the formal wording the SPA uses.
  - The same jar holds an email theme (`src/email`, plain Keycloak
    properties, no React): only the verification and password reset
    texts are ours, Keycloak's templates and layout stay. Emails go out
    in the language the user signed up in.
  - Backend tests run the stock Keycloak image. The realm names a theme
    that image doesn't have, so Keycloak falls back to its own
    server-rendered pages, which the login test reads the form from.
- Three ways to get an account:
  - Public self-sign-up for individual clients, on the themed register
    page. This is the only one increment 7 builds.
  - A company master account invites its child accounts.
  - Internal staff invites, grouped by company structure or region.

  The last two map to Keycloak Organizations: a company (or the internal
  staff) is an organization, invites are its email invitations, and
  sub-accounts or regions are organization groups (26.6+). Organizations
  can't nest and have no inheritance, so the master/child account tree
  and inherited data (e.g. sender address) live in Postgres, keyed by the
  organization id. That arrives with the first business slice, not
  before.
- `directAccessGrantsEnabled` (Resource Owner Password Credentials) is on
  for the `awb-backend` client so tests and manual HTTPie/curl
  verification can get a user token directly, without any browser
  involved. Real logins don't use it (see the BFF bullet above); it stays
  on for tests only and should be off in any non-dev realm.
- Google sign-in: deferred. Customers are mostly companies on plain
  email/password accounts, often several per company, so social login
  isn't a priority. The plan below stands for when it comes back.
  It needs a real Google OAuth Client
  ID/Secret from Google Cloud Console, which only a human with access to
  that console can create - nothing to implement until that exists. Plan
  once it does: register Google as a Keycloak Identity Provider (broker).
  Account linking by email (the actual feature request - a Google sign-in
  should tie to an existing email/password account with the same email)
  is Keycloak's stock "First Broker Login" behavior, not custom code:
  default behavior prompts the user to confirm the link by signing in
  with their existing password rather than auto-linking on email match
  alone, which is the safer choice (an IdP asserting an email it doesn't
  fully control, or a typo'd/shared mailbox, shouldn't be enough on its own
  to take over an existing account). Keep that default rather than
  switching to full auto-link unless a real reason shows up. Client
  ID/Secret go in `.env` once they exist - never in the committed realm
  JSON, unlike the throwaway `awb-backend` dev secret, because a real
  Google Cloud credential has real consequences if leaked.
  - The earlier worry that brokering sends the browser through
    Keycloak's pages no longer applies: with the BFF login, those pages
    are user-facing and themed anyway.

## Access logging

- One structured log line per finished request
  (`logging/AccessLogFilter.java`): method, path, status, duration,
  calling client (JWT subject, or `"anonymous"`). Uses SLF4J's fluent
  key-value API rather than MDC, so there's no push/clear discipline to
  get wrong across threads.
- Registered as the *outermost* filter - specifically so it still runs,
  and logs the real status, when `RateLimitFilter` rejects a request with
  `429`. Placed the other way round, a rejected request would never reach
  this filter and the rejection would go unlogged. See
  `security/SecurityConfig.java` for the filter ordering.
- When an exception escapes the chain, the filter logs 500 unless the
  response was already committed. The container only sets the real 500
  after the filter returns, so `getStatus()` alone would still read 200.

## Deployment

- Dockerized from the start: multi-stage `backend/Dockerfile` (JDK build
  stage, JRE runtime stage), `docker-compose.yml` at the repo root running
  the app alongside Postgres, Redis, and RabbitMQ.
- Image:
  - The jar is unpacked with Boot's `-Djarmode=tools extract --layers`.
    Dependencies sit in their own layer (~75 MB), so a code-only change
    ships a layer of about 30 KB.
  - `-XX:MaxRAMPercentage=75`, because the JVM default caps heap at 25%
    of container memory. It stays in the exec-form ENTRYPOINT so Java is
    PID 1 and gets SIGTERM for graceful shutdown.
  - Both base images are pinned by digest, so a rebuild is repeatable.
    The tradeoff is that base-image CVE fixes only land when someone
    bumps the digests by hand.
  - The compose healthcheck hits `/actuator/health/liveness` on 9000, not
    overall health, which goes 503 while Redis is down (see Security,
    rate limit). The image has no curl/wget and `/bin/sh` is dash, so the
    check is a raw HTTP request through bash's `/dev/tcp`.
- Compose sets a memory limit on every service, sized at about twice
  what each one idles at, so a leak or a bad heap setting fails locally
  first. No CPU limits: they would only slow down Keycloak's and the
  JVMs' startup bursts. The app's 1 GB gives a 768 MB heap. Under 2 GB
  the JVM also picks Serial GC over G1, which is fine at this size but
  worth revisiting when a production limit is chosen (increment 11).
- `/actuator/info` shows Maven `build-info` (group, artifact, version,
  commit). The build time is turned off because the parent pins a fixed
  1980 timestamp for reproducible builds. The image's build context is
  `backend/`, which has no `.git`, so CI passes the commit in as the
  `COMMIT` build argument; local builds show `unknown`. The pom version
  stays `0.0.1-SNAPSHOT`: a release is named by its image tag, not by
  the jar.
- Images (increment 11): CI's `images` job builds the four that ship
  (`waybill-app`, `waybill-keycloak`, `waybill-web`, `waybill-postgres`) after the jobs
  that test their contents pass, and pushes them to GHCR
  (`ghcr.io/simichanga/`) on master. GHCR because the repo is already on GitHub and the workflow's
  own token can push; an internal registry replaces it later.
  - Every image is tagged with the full commit SHA, nothing else, so a
    tag always names exactly one build. `waybill-postgres` is the exception,
    tagged by its source tree ("Backups" below). A `vX.Y.Z` git tag runs
    `release.yml`, which adds `X.Y.Z` to the SHA images in the registry
    without rebuilding, so a release is the image CI tested. No `latest`:
    a deploy always names what it runs.
  - Trivy scans each image (OS packages and bundled libraries) with the
    same gate as the SBOM scan, before the push. A finding that only an
    upstream release can fix, like a library inside Keycloak or Caddy,
    goes in `.github/trivy-ignore.yaml` with a reason and an expiry date,
    so CI fails again when it is time to re-check. Our own dependencies
    are bumped, never ignored.
- CI: `.github/workflows/ci.yml` builds and runs the full Testcontainers
  suite (`mvnw clean verify`) on push to `master` and on pull requests.
  It runs on GitHub; `act` runs it locally (command in the README),
  though from a Windows checkout two jobs only pass on GitHub: the mounted
  `mvnw` loses its exec bit, and act's runner image has no Maven for the
  Keycloak theme. The Testcontainers host override
  `act` needs stays out of `ci.yml`: GitHub runners have Docker on the
  host and don't need it.
- Quality gates, all bound to `verify` so CI runs them with no workflow
  change:
  - Formatting: spring-javaformat, Spring's own style. It keeps the tabs
    the code already had, where google-java-format and Palantir can't.
    Spotless with the Eclipse formatter was tried too and rejected for
    joining builder chains onto one line.
    It runs on `verify`, not `validate`, so the image build
    (`package -DskipTests`) never fails on formatting.
  - `.gitattributes` forces LF (CRLF for `*.cmd`). With
    `core.autocrlf=true` on Windows, a working tree can otherwise end up
    CRLF and differ from what the Linux CI runner checks out.
  - SpotBugs `check` at the default threshold, failing the build. Chosen
    over Error Prone, which hooks into javac and so would also run inside
    the image build and need JDK module flags.
  - SBOM: Boot's parent configures the CycloneDX plugin once it's
    declared, so `META-INF/sbom/application.cdx.json` (runtime
    dependencies only) ships inside the jar.
  - CI scans that SBOM with Trivy and fails on HIGH/CRITICAL CVEs that
    have a fix (`--ignore-unfixed`), so a failure is always actionable.
    Trivy runs as a digest-pinned image, not through a marketplace
    action, so a repointed tag can't change what runs in CI. The first
    scan caught Boot 4.1.2's `amqp-client` 5.30.0; it was overridden
    until Boot 4.2 shipped 5.37.1.
  - JaCoCo writes a report only, no threshold. On this little code a
    threshold would mostly measure the plumbing tests. Revisit when
    increment 8 sets the convention for testing business logic.
- Profiles: `application.yml` holds the dev defaults, and the tests run
  on it. `SPRING_PROFILES_ACTIVE=prod` layers `application-prod.yml` on
  top, holding only what differs:
  - Trace sampling drops to 0.1.
  - The rate limits come from required `RATE_LIMIT_WINDOW`,
    `RATE_LIMIT_FLOOD`, `RATE_LIMIT_DOCS`, `RATE_LIMIT_ANONYMOUS`,
    `RATE_LIMIT_USER` and `RATE_LIMIT_INTEGRATOR`, since there are no
    tested numbers to ship. If one is missing, startup fails on binding.
  - Log levels aren't split. Both run at INFO and nothing logs below it
    yet.
  `ProdProfileTests` checks the bound values, because a mistyped key is
  silently ignored.
  - The image sets `SPRING_PROFILES_ACTIVE=prod` itself (increment 11),
    so a deploy that forgets the profile fails on the missing rate limits
    instead of running dev values. Dev compose sets it back to `default`.
    A marker variable that turns on a startup check was the other option;
    it fails open, since forgetting the marker is the same mistake.
  - Staging and production both run `prod`. Whatever differs between
    them is an environment variable, never another profile name: setting
    the variable to anything without `prod` (say `staging`) replaces the
    image's default and runs dev values again.
- Production realm (increment 11): `keycloak/realm-awb.json`, realm
  `awb`, applied by keycloak-config-cli on every deploy rather than
  imported once. Realm changes keep coming (several so far in dev), and a
  one-time import would leave every later change to be redone by hand in
  each environment, where staging and production drift apart.
  - The template is the dev realm minus what is dev only: no users, no
    `other-client` or `awb-integrator-dev`, and `awb-backend` with no
    secret and no grants, only the audience the API checks (audit S5).
    The `awb-web` secret, the public URL, the back-channel URL and the
    SMTP server are `$(env:...)` placeholders filled from the deploy's
    environment, so nothing secret is committed (audit S6). A missing
    variable fails the apply.
  - The CLI deletes only what it created itself (its remote state), so
    integrator clients made by hand in the admin console survive a
    deploy. The `awb-web` secret is reset to the environment's value on
    each run, which is how it gets rotated.
  - Runs with `IMPORT_CACHE_ENABLED=false`. With the cache on, the
    default, an unchanged file is skipped, so a setting changed by hand
    would outlive every deploy until the file next changes.
  - `RealmFilesTest` compares the two realm files outside the parts meant
    to differ, so a setting changed in one fails the build until the
    other has it too. `ProdRealmTests` applies the template twice to a
    real Keycloak.
  - `realm-awb-dev.json` keeps Keycloak's own import: dev resets the
    realm often, and the tests use its password grant and test user.
- Keycloak image: built with `kc.sh build` (Postgres, health on,
  `/auth`), so staging and production run `start --optimized` and skip
  the rebuild Keycloak otherwise does on every start. Dev compose runs
  `start-dev` on the same image. Health is on the management port,
  `9000/auth/health/ready`.
- Edge (increment 7): a Caddy container (`caddy/Caddyfile`) on port 80
  is the only way into the app and Keycloak; neither publishes a port
  to the network. It proxies `/api`, `/.well-known/oauth-protected-resource`
  and the login paths (`/oauth2`, `/login/oauth2`, `/logout`) to the app
  and only `/auth/realms/awb-dev` and `/auth/resources` to Keycloak, all
  on one origin, so there is no CORS. Other `/auth` paths are 404: the
  admin console and the master realm are not on the public origin.
  Everything else goes to the SPA's `web` container (see "Frontend").
  - The dev infra ports (Postgres, Redis, RabbitMQ, Mailpit, Zipkin,
    Prometheus, Grafana, the dev tools) are published on `127.0.0.1`
    only, because the machine sits on a tailnet and LANs and several of
    these tools have no login. Port 80 is the only one open to the
    network. Keycloak's admin console is on `127.0.0.1:8180`, with
    `KC_HOSTNAME_ADMIN` set to match.
  - Redis requires a password (`REDIS_PASSWORD`): it holds the session
    tokens, and the compose network is not the only way to reach it.
  - The dev tools page (`devtools/`, port 8000) lists every tool with its
    dev login and whether it answers. Its own Caddy fills the logins from
    `.env` into `credentials.json` (only the variables compose passes it)
    and probes each service over the compose network at `/probe/<name>`.
    The browser reads those probes instead of calling the tool ports,
    because the ports are loopback-only: a probe from a laptop's browser
    would only ever see the edge. The probe list is fixed in the
    Caddyfile, so it is not a proxy to arbitrary hosts. The page is dev
    only, since it shows the logins to anyone who can open it; to see it
    from another device use `tailscale serve --bg --http=8000
    http://127.0.0.1:8000` and turn it off after.
  - Chosen over Traefik and nginx for the compose stage. It has
    automatic TLS, picks up scaled replicas through Docker DNS without
    the Docker socket, and needs one short config file. Traefik's real
    advantage, routing only to replicas whose healthcheck passes, matters
    once rolling deploys exist. On Kubernetes, the edge gets chosen again
    as a Gateway API controller (Traefik or Envoy Gateway).
  - The proxy stays thin (TLS, routing, forwarded headers), so swapping
    it touches nothing else. Security headers come from whatever serves
    the response: Spring Security for the API, the `web` container for
    the SPA. HSTS waits for TLS.
  - The app reads `X-Forwarded-*` (`server.request.header.forwarded.strategy:
    web-server`, Tomcat's own handling), so the rate limiter keys on the
    real client and RFC 9728's `resource` is the public URL. Tomcat
    trusts these headers from any private-range address, which is why
    the app must not publish a port:
    a request from the host arrives from Docker's gateway, which is in
    that range, and could set its own `X-Forwarded-For`. Caddy replaces
    any incoming forwarded headers with what it saw, so clients can't
    spoof them through it.
  - Keycloak runs with `KC_HTTP_RELATIVE_PATH=/auth`, so Caddy proxies
    without stripping the prefix, and `KC_PROXY_HEADERS=xforwarded`. The
    test Keycloak container uses the same path.
  - Plain HTTP for now, TLS is on the backlog. On Docker Desktop every
    host request reaches Caddy from the same gateway address, so locally
    all of them share one rate-limit bucket, same as before the proxy.
- Staging and production (increment 11): `deploy/compose.yml`, one file
  for both, run as `docker compose -p <project> --env-file <file>`. The
  runbook is [deployment.md](deployment.md).
  - Same file, different env file, so staging tests the production
    setup rather than a cousin of it. Compose's `${VAR:?}` makes any
    missing variable fail before a container starts.
  - The app gets 2 GB and G1 (`JAVA_TOOL_OPTIONS=-XX:+UseG1GC`), since
    the VM size isn't known; the JVM would pick Serial below 2 GB.
  - Keycloak uses its own database user, and `KC_CACHE=local` in the
    image. The default clustered cache saw a replaced container as a
    split brain on the next start. More than one Keycloak node needs a
    new image anyway.
  - The edge passes `X-Forwarded-Port` from the Host header. Without it
    Tomcat assumes the scheme's default port, and staging on `:8090`
    sent Keycloak a login redirect for `:80`. Without a port in the Host
    header, the header is empty and Tomcat falls back to the default, as
    before.
  - No observability services: nothing in production collects traces or
    metrics yet, so trace export is off. Where they go is open (roadmap
    backlog).
  - Staging runs on the developer PC beside dev for now (project
    `awb-staging`, edge on 8090), sending mail to dev's Mailpit.
- Deploys and rollback (increment 11): `deploy/deploy.sh` does a deploy,
  run by `.github/workflows/deploy.yml` on a self-hosted runner per
  environment, or by hand. Runbook in [deployment.md](deployment.md).
  - Staging takes every master commit whose CI passed, never one behind
    what it runs (CI runs can finish out of order). Production, and any
    rollback, is a manual run that names the version. One script for
    both, so production runs the path staging already ran.
  - The script refuses to run unless the checkout is at the version's
    commit: the compose file mounts the realm, the Caddyfile and the
    RabbitMQ plugins from it.
  - It writes the version into the env file, so a hand-run `up` keeps
    it, and logs every deploy next to the env file. Rollback is a deploy
    of the last good version from that log.
  - Compose doesn't recreate a container when only a mounted file
    changed, so the script restarts Caddy or RabbitMQ when theirs did.
  - Stop and replace, not rolling: the app is down for the seconds a new
    container takes to get healthy. Zero-downtime deploys wait for a
    second app replica and an edge that routes on health (above).
  - A rollback re-applies the older realm file, and keycloak-config-cli
    deletes what it created that the older file doesn't have. A role
    added in one version, assigned by hand, and rolled back loses those
    assignments, so a rollback across a realm change needs a look first.
  - The runner runs as the host user that runs Docker, and the job logs
    in to GHCR with its own token in a throwaway Docker config. A
    self-hosted runner runs whatever workflow targets its labels, so on
    a public repo workflows from outside contributors must need approval
    (the Actions setting for fork pull requests) before a runner is
    registered. The deploy workflow only runs when the repository
    variable `DEPLOY_ENABLED` is `true`.
- Backups (increment 11): `deploy/backup.sh` and `deploy/restore-test.sh`,
  run on a schedule on the host: systemd timers, Windows tasks on the
  developer PC. Runbook in [deployment.md](deployment.md), plan in
  [disaster-recovery.md](disaster-recovery.md).
  - WAL-G archives WAL continuously (`archive_timeout` 60s, so RPO about
    a minute) and takes nightly base backups: point-in-time restore. A
    nightly `pg_dump` into restic stays beside it as the independent,
    logical copy.
  - WAL-G over pgBackRest: one binary in the Postgres image, writing to
    a path like restic does. It only ships glibc builds, so the image
    builds it from source on Alpine; moving the data directory to a
    Debian image would change the C library its text indexes were sorted
    with. Encrypted with libsodium, since the archive sits on a share.
  - `waybill-postgres` is tagged by the git tree of `postgres/`, not the
    commit, so a deploy restarts the database only when its image
    changed, and a rollback gets the image that version had. CI pushes a
    tree tag once and never overwrites it. The image rebuilds gosu with
    a current Go, since the base image's is flagged by the scan.
  - Archiving is configured in compose, not the image, so the restore
    tests' scratch containers from the same image archive nothing.
  - Scripts in this repo, not a backup platform: two databases on one
    host don't need one, and the scripts version with the compose file.
  - restic for encryption, deduplication and retention, run from a
    pinned image so the host needs only Docker. It writes to a path, so
    an NFS mount and a local folder look the same.
  - The restore test restores into a throwaway Postgres with no network,
    not into the live server, and doubles as the check that backups
    still run.

## Repo layout

- Backend code lives under `backend/`, not at the repo root, so a future
  frontend can sit alongside it (`frontend/`) without restructuring
  anything that already works.
- `docker-compose.yml` lives at the repo root since it will eventually
  orchestrate more than just the backend.

## Developer docs

- The docs are the repo's Markdown: the root README and `docs/`.
  `docs/site/` builds them into a static site with VitePress, served by the
  `docs` compose service on `127.0.0.1:8083` and linked from the dev tools
  page. The files stay plain Markdown that reads the same on GitHub. The
  site's source dir is the repo root, so a page's URL is its repo path and
  relative links work unchanged; nothing is copied into `docs/`.
- VitePress over Docusaurus and Starlight: it takes plain Markdown with the
  `#` heading as the title, where Starlight wants frontmatter in every
  file, and it is the smallest of the three. It brings Vue, which nothing
  else here uses, so custom code stays at one component (Mermaid).
- The stable line, 1.6.4, still depends on Vite 5, whose dev server has
  HIGH advisories. `overrides` moves it to Vite 6.4.x, which is patched and
  inside the Vue plugin's supported range. Drop the override once a stable
  VitePress 2 is out.
- Mermaid draws in the browser, loaded only on pages that have a diagram.
  Search is VitePress's local index, no third-party service.
- The build fails on a link to a missing page. CI builds the site, so that
  is the link check for every Markdown file.
- Dev only, on loopback, not on the edge: the pages describe internals,
  the security audit included, and port 80 is open to the network. Its own
  port rather than a path on the dev tools page, because URLs that mirror
  repo paths start at `/`. The public `/docs` on the edge is springdoc's
  API reference (see "API conventions").
- Its CSP allows inline script and style, for VitePress's dark mode check
  and Mermaid's SVG styles. It still keeps every request on the origin.

## Frontend

- Stack decided: React + Vite + TypeScript. No meta-framework (Next.js
  or similar) - everything the frontend will call lives behind
  `/api/v1/**` and requires auth already, so there's no SSR/SEO case to
  justify one. Plain Vite's SPA template is the smaller, simpler option
  for now.
- Auth is decided (BFF, see "User accounts"). The SPA never handles
  tokens: it calls `/api` on the same origin with the session cookie and
  sends the CSRF token on writes.
- Signed in or not is one call: `GET /api/v1/me` answers 200 or 401.
  The API never redirects a browser, so the SPA doesn't have to tell a
  login page apart from data. Sign in is a full page navigation to
  `/oauth2/authorization/keycloak?lang=ro|en`. Spring passes the
  language to Keycloak as OIDC `ui_locales`
  (`security/UiLocalesAuthorizationRequestResolver.java`), so its pages
  open in the language picked in the SPA, not the browser's. Only `ro`
  and `en` are passed on. The other way, a switch on Keycloak's page
  doesn't change the SPA's remembered choice.
- Sign out is a `fetch` POST to `/logout` with `X-XSRF-TOKEN`. Spring
  redirects to Keycloak's end-session endpoint, which redirects back to
  `/`. All of it is one origin behind the proxy, so fetch follows the
  chain and Keycloak's SSO cookies get cleared on the way. A plain form
  POST would need the token as a `_csrf` field, and `csrf.spa()`
  expects that one masked, not the raw cookie value.
- The SPA never shows a password field. Sign in and register are
  Keycloak's pages, themed to match (see "User accounts"). Its "create
  an account" hint
  points there: building a registration URL by hand would skip Spring's
  state and PKCE.
- Served by its own `web` container (`frontend/Dockerfile`: a Node build
  stage, then Caddy with `dist/`), not baked into the edge proxy. The
  frontend ships on its own release cycle, scales like the app, and
  maps onto a Kubernetes Deployment, or a CDN bucket later, without the
  edge changing.
  - Cache headers make that CDN move a no-op: `/assets/*` has content
    hashes in the names and is cached for a year (`immutable`);
    `index.html` and everything else is `no-cache`, so a deploy shows up
    on the next load. A missing asset 404s rather than falling back to
    `index.html`, which would then be cached for a year.
  - Headers on the same footing as Spring's: nosniff, `X-Frame-Options`,
    no referrer, and a CSP of `default-src 'self'`. Vite's inlining of
    small files as `data:` URIs is turned off so the policy needs no
    exception. Fonts are self-hosted (`@fontsource-variable/inter`), no
    third-party requests.
- Dev: `npm run dev` with `WEB_UPSTREAM=host.docker.internal:5173` on the
  edge proxy (README). The browser stays on `PUBLIC_URL`, so redirect
  URIs and cookies behave as in compose. Vite proxying to the backend
  instead would put the browser on `:5173`, which the realm doesn't
  allow as a redirect.
- Romanian by default, English on request, remembered in `localStorage`.
  A plain dictionary in `src/i18n.ts`; a library can come with real
  screens.
- Branding is a fictional carrier's: a small SVG mark (a route drawn as
  a W) next to the name set in the page's font, and a deep teal,
  `#0f6b5a`. Plain CSS with custom properties for now.
- Stack for the screens that follow (decided; each piece arrives with the
  first screen that needs it, not ahead of it):
  - Build and lint: Vite 8 and oxlint, already in place. Prettier for
    formatting.
  - Routing: TanStack Router. Typed route and search params (a tracking
    page at `/track/$awb` can't be linked with a bad shape), route-level
    code splitting, and loaders that prefetch into the cache below.
  - Server state: TanStack Query. It caches, dedupes and retries calls.
    There is no global store: URL state belongs to the router, form state
    to the form, the rest to `useState`.
  - API client: types generated from the backend's OpenAPI document
    (openapi-typescript, with openapi-fetch). CI regenerates them, so an
    API change that breaks the SPA fails the build instead of production.
  - Forms and validation: React Hook Form with Zod.
  - i18n: Lingui. Messages are compiled at build time, the runtime is
    small, and ICU plurals matter for Romanian. Replaces the plain
    dictionary in `src/i18n.ts` once there are real screens.
  - Styling: CSS Modules over the existing custom properties, no runtime
    CSS-in-JS. Headless accessible primitives (Radix or React Aria) when
    a dialog or menu is needed, never a styled component kit.
  - Tests: Vitest with Testing Library and MSW for the API, plus
    Playwright end-to-end in the repo (today only a local scratch check)
    and run in CI. axe checks on each screen.
  - Speed: per-route code splitting, a bundle size budget enforced in CI,
    self-hosted fonts (already), and hashed assets cached for a year
    (already). The React Compiler is not needed until profiling shows a
    render problem.
- Tests, formatting and CI for the frontend can land now, since the two
  existing screens give them something to check. The rest waits for the
  tracking screen.

## Tracking and domain model

- Track and Trace is designed as its own service with its own model, not
  ported. How a legacy system behaved is input, not a spec to match.
- Business code is package-by-feature: `dev.simi.waybill.tracking` holds its
  controller, service, repository and DTOs together, and keeps what
  doesn't need to be public package-private. `security`, `error` and
  `logging` stay as infrastructure packages. A feature depends on
  infrastructure, never on another feature's internals.
- The service has two sides. The read side (the lookup) is increment 8.
  The write side is scan events coming from office workers, devices and
  integrators; it arrives with the queue in increment 9. Events are an
  append-only log and the current status is derived from them, so history
  is never rewritten.
- Increment 8 reads seeded events. Seeding goes through the same
  migrations tool as the schema, not a side script.
- Event types, statuses, sources and kinds are Java enums with explicit
  `smallint` codes, the only definition of what the codes mean. The list
  is provisional (see the roadmap): event meanings follow the published
  UPU EMSEVT codes where one fits, not yet checked against M40. Once
  production exists codes are only added, never renumbered or reused.
  Precedence follows the item's journey, in steps of 10 so a new type
  fits between two without renumbering, since the item stores it. A
  terminal status (delivered, returned) only changes through a staff
  correction. A reference table of codes and names in the database comes
  with the first reader that isn't our Java code (BI, the archive
  export); until then it would be a second copy to keep in step.

### Volume targets

Planning assumptions, not measured. The general
baseline is about 100k items a day. Large platform clients (Temu and
similar) add at least ten times that, so the design target is 1M items a
day. Assumed: about 10 scans and 5 lookups per item, peak days at 3x the
average (11.11, Black Friday, December), the peak hour at about 2x the
average working hour.

| | Average day | Peak day | Peak rate |
|---|---|---|---|
| Items | 1M | 3M | ~170/s |
| Scan events | 10M | 30M | ~1.7k/s, bursts ~5k/s on bag scans |
| Public lookups | 5M | 15M | ~1-2k/s |
| Event storage (row and indexes, ~280 B) | ~3 GB | ~8.5 GB | ~1 TB hot at 12 months |

Load tests aim at 2x the peak day. This fits one Postgres primary with a
standby: no sharding, no separate read store, no Kafka. That stops being
true roughly ten times beyond the target, not at it. What the volume does
force is below: partitioning, retention, batched writes and the number
allocation, all decided before the first real write, because each is a
table rewrite or a renumbering to change later.

Since July 2026 the EU charges duty on low-value postal parcels. That
pushes platforms toward bulk import and local last-mile delivery, which
means items carrying our domestic numbers rather than foreign ones.

### AWB number (direction: UPU S26, S10 until its spec is in hand)

The target is S26, the UPU's newer and longer item identifier: S26-8
(2022), the UPU's take on the ISO 15459 unique identifier, usable for
all postal products, with a new structure starting `JJ2ppp` (UPU version
[history](https://www.upu.int/UPU/media/upu/documents/Standards/UPU-Technical-Standards-version-history.pdf); `ppp` is presumably the issuer code assigned under S31).
The rest of its text is not in the repo: the length, character set and
check character are unknown, and UPU standards are ordered from the UPU.
Everything below is written for S10.
Until the S26 spec is in hand, S10 is the working format and the
allocation decisions below (one sequence per indicator, capacity, reuse
window) are provisional: S26 changes the capacity arithmetic and may not
use indicators at all. The code is stored as unbounded text with a
`kind`, so S26 needs no schema change (ISO 15459 allows up to 35
characters, unconfirmed for S26). `AwbNumber` is a sealed interface with
one implementation per format: `S10Number` now, an S26 one once its text
is in hand. S10 stays either way, since items from other operators carry
it. Legacy codes are not an `AwbNumber`: they exist only as alias rows
(`kind` `LEGACY`) pointing at migrated items, so nothing from the old
format reaches the domain.

The direction is to adopt a UPU standard and not design a format. Legacy
codes are assumed to be an older in-house shape (two letters and eleven
digits, no country code) that can't be mapped one-to-one onto S10, so they
are kept only as aliases. What S10 is:

- S10 is 13 characters: a two-letter service indicator, eight serial
  digits, one check digit, and the two-letter country code of the issuer
  (`RR123456785RO` shape). Defined by UPU standard S10-12.
- Check digit: multiply the eight serial digits by 8, 6, 4, 2, 3, 5, 9, 7
  and add them up (S), then C = 11 - (S mod 11). C of 10 becomes 0 and 11
  becomes 5. For serial 47312482, S is 200 and the digit is 9.
- First letter of the indicator says the kind of item: C parcel, E EMS,
  L tracked letter, R registered letter, V insured, U other letter post.
  Some ranges are reserved for domestic use only (e.g. `BA`-`BZ`,
  `NA`-`NZ`, `PA`-`PZ`, `ZA`-`ZZ`).
- Serials may not be reused within 12 months; 24 or more is recommended.
  Each country's designated postal operator manages the numbers.
- Capacity is 100 million serials per indicator and country. S10 says
  nothing about guessability, so a public lookup keyed on it is
  enumerable and needs its own limits.

Whatever is chosen, two things follow. The internal id (UUID or similar)
stays separate from the public tracking number, so the format can change
without touching foreign keys. And old numbers already on printed labels
must still resolve after migration, so the legacy number is kept as an
alias.

Allocation (decided). Encoding a region in the serial would leave about
1M numbers per region and indicator, which a busy region fills in about
a month, well inside the 12-month reuse ban. At the volume targets above,
24 months of numbers is about 730M, more than seven indicators' worth.

- Serials carry no meaning. Region, service and client are columns on
  the item, not digits in the number.
- One Postgres sequence per indicator. Gaps are fine, S10 doesn't care.
- A service can draw from several indicators, and the allocator moves to
  the next when one is used up. Domestic items use the domestic-only
  ranges (`BA`-`BZ`, `NA`-`NZ`, `PA`-`PZ`, `ZA`-`ZZ`), 104 indicators of
  100M each, so capacity is a matter of configuration, not format.
- Large integrators that print labels offline get blocks of numbers
  reserved in advance.
- A number is unique only within the retention window (see below), since
  S10 allows reuse after it. Lookup returns the newest item with that
  number. Migrated items keep their full legacy code as an alias, which
  is many-to-one against the serial, so the alias table is keyed by the
  whole code.

### Event storage and retention

- Retention (decided): items and events stay in Postgres for
  12 months and keep resolving publicly, then whole partitions are
  exported to cold storage with personal data removed. The legal floors
  below still apply to the archive: it must stay retrievable for 18
  months and for as long as an inquiry or dispute is open, so cold
  storage is not deletion. Legal sign-off is still worth getting.
  Billing records live in their own tables and follow accounting rules.
  The rules this rests on:

  | Source | Rule |
  |---|---|
  | OUG 13/2013, art. 40-41 | Complaints within 6 months of posting; court within 6 months domestic, 1 year cross-border; undelivered items kept 18 months |
  | UPU Convention Regulations, 17-005 | International service documents kept at least 18 months; anything in an inquiry or dispute until it is settled |
  | UPU S10 | No number reuse within 12 months, 24 recommended |
  | Law 82/1991 (after Law 36/2023) | Accounting documents 5 years, financial statements 10 |
  | Union Customs Code, art. 51 | Customs records at least 3 years |
  | GDPR | Personal data no longer than needed |

  12 months sits under the 18-month floor, so the archive carries that
  duty, not Postgres. It also equals the S10 minimum reuse window rather
  than the recommended 24, so serial allocation must not wrap inside 24
  months: sequences only move forward and a number is never reissued
  while its item is in cold storage. An item under an open complaint or
  inquiry carries a legal hold and is not archived until it clears. After
  archiving, a public lookup no longer finds the item; the staff tool
  reads the archive.
- Partitioning: the event table is partitioned by month from its first
  migration, on the item's creation month copied onto each event, not the
  event or arrival time. A late or offline scan still lands in its item's
  partition, a timeline read touches one partition, and archiving
  is detaching whole partitions by item age. Postgres requires the
  partition key in the primary key, which is why this is fixed up front.
- Writes come off the queue in batches (multi-row insert or `COPY`), so a
  burst of thousands of scans a second is a few hundred statements.
  RabbitMQ quorum queues carry that rate.
- Every scan carries an id generated by its source, with a unique
  constraint, so a device or queue retry can't record it twice.
- Status is derived from event time and type precedence, not arrival
  order, because devices scan offline and sync late. The item keeps its
  current status in a column, updated in the same transaction as the
  event, so a lookup doesn't replay the timeline.
- Bags: most platform volume moves consolidated, one bag scan standing
  for hundreds of items (the UPU models items, receptacles and
  dispatches). A bag scan is written onto each item's timeline, and the
  event records the bag id. Reads stay a single index range per item.
  Storing the bag scan once and joining through membership would save
  rows, at the cost of every read; the bag id keeps that switch possible
  if storage ever forces it.

### Schema (increment 8)

Reviewed against the volume targets; the arithmetic is in
[capacity-estimates.md](capacity-estimates.md).

- `item_number`: not partitioned. Primary key `(code, item_month)`, plus
  `item_id` and `kind`. A public number resolves in one probe to the
  item's month, so the partitioned tables are pruned. It is also the alias
  table. Lookup takes the newest row for a code: other operators may reuse
  a number after 12 months, and our rows can outlive that (legal hold, a
  late archive run). An event dated well before the matched item was
  created goes to `late_event` (see "Ingestion"). Archiving deletes its rows in batches of about 10k.
- `item`: partitioned by `item_month` (its creation month, the same name
  on all three tables since it is the join and pruning key), `id` is
  `uuidv7()`. `fillfactor` 85, and the status columns are never indexed,
  so status updates stay HOT. The item keeps the status, the time and the
  precedence of the event that set it, and the update is conditional
  (only when the new event is later by time, then precedence), so late
  and repeated events write nothing. Batches are
  sorted by `(item_month, id)` and capped at about 1000 items per
  transaction, so they can't deadlock.
- `tracking_event`: partitioned by `item_month`, append-only. The primary
  key is `(item_id, occurred_at, id, item_month)` with `INCLUDE` for what
  a timeline shows, so it is both the uniqueness rule and the timeline
  index, and a timeline is an index-only scan. Small types: event type
  and source as `smallint` mapped to Java enums (the status follows from
  the type, so it isn't stored per event), facility as an
  int id, the source event id as `uuid`, and the zone as a UTC offset in
  minutes next to the `timestamptz` (M40 needs local time with offset, not
  a zone name). Columns are ordered by width to avoid padding. No foreign
  keys.
- Dedup key: `(source, source_event_id, item_id, item_month)`. `item_id`
  is in it because one bag scan becomes a row per item with the same
  source event id. Sources send time-ordered ids (uuidv7 or ULID); random
  ones make that index random-write hot.
- `item_month` is checked against the month inside the item's uuidv7, so a
  wrong month, which would hide an event from pruned reads, can't be
  written. Migrated items get a uuidv7 built from their creation time.
  Month boundaries are UTC.
- `bag`, `bag_item` and `held_bag_scan` came with bags (`V3`). `bag` is
  one row per closing, not partitioned (tens of thousands a day, found by
  code). `bag_item` is about a row per item per bag it travels in, two
  million a day at the target, so it is partitioned by the bag's month
  (the month inside the bag's uuidv7, from its closing time) like the
  events; its primary key `(bag_id, code, bag_month)` is the expansion's
  index range. `late_event` (`V2`) gained `bag_id` so an item announced
  after its bag scan keeps the bag. The archive's held tables come with
  archiving. `V1` has `facility`,
  `item_number`, `item` and `tracking_event`. `facility` holds code,
  name, country, county (ISO 3166-2) and kind; exchange offices abroad
  are facilities too. Item columns with no source yet (service, client,
  region) are added when something fills them: a nullable column with no
  default is a catalog-only change at any size. Archiving's batched
  delete from `item_number` will need an index on `item_month`, added
  with it (`CREATE INDEX CONCURRENTLY`).
- Partitions: no `DEFAULT` partition. It blocks `DETACH PARTITION
  CONCURRENTLY`, and a stray row in it blocks creating that month.
  `ensure_partitions(months_ahead, from_month)` creates the item and
  event partitions up to three months ahead and skips those that exist.
  Postgres refuses storage options on a partitioned table, so each
  partition gets them when it is created. `CREATE TABLE ... PARTITION OF`
  takes an `ACCESS EXCLUSIVE` lock on the parent and so queues behind any
  running read, then blocks every read after it; the function creates a
  standalone table and attaches it, which takes `SHARE UPDATE EXCLUSIVE`,
  under a `lock_timeout`. Every replica runs it, so it takes an advisory
  lock held to the end of the transaction (a session lock would stay on
  some PgBouncer server connection). The app (`PartitionMaintenance`)
  calls it at startup and hourly, each call in its own transaction, and
  publishes `tracking.partitions.months.ready`; alert when it drops below
  2. A failed check is counted and retried on the next run. An event
  with no partition goes to the dead-letter queue.
- Vacuum: partitions get aggressive autovacuum settings, including an
  insert threshold so index-only scans have a visibility map, and are
  frozen once quiet (about two months after creation), so anti-wraparound
  vacuum never hits many 100 GB partitions at a random time.
- Legal hold: a month can't be detached with some rows kept. Before the
  detach, held items, their events and their `item_number` rows are copied
  into unpartitioned `item_held` and `tracking_event_held`, and lookup
  checks those too.
- Late events for archived items: the `item_number` row and the partition
  are gone, and ingestion never guesses a month. The event goes to an
  unpartitioned `late_event` table keyed by code. The staff tool reads it
  next to the archive. It doesn't change the archived item's status and
  isn't public. Retention follows the archive's. Chosen over rejecting to
  a dead-letter queue (the scan is lost, staff handle it by hand) and over
  reopening the item (cold storage has personal data removed, so the item
  can't be rebuilt, it breaks the no-reissue rule, and it opens a replay
  path). Rare in practice: open disputes carry a legal hold.
- Clocks: an event whose `occurred_at` is more than 10 minutes after its
  `received_at` is clamped, since one device clock running ahead could
  pin a status (see "Ingestion"). The precedence tie-break and how a staff
  correction overrides a terminal status are defined with the event types.
- Flyway connects to Postgres directly (it takes a session advisory lock).
  The app behind PgBouncer in transaction mode needs PgBouncer 1.21 or
  later with `max_prepared_statements`, or `prepareThreshold=0`.

### Ingestion

Decided for increment 9. The write side takes scans in
batches (`ScanIngestion`) and writes, in one transaction: the items that
scans create, the events, and the status they move. A batch commits or
fails whole, so retrying it is always safe.

- Only a birth event (announced electronically, or posted at the counter)
  creates an item for a number we don't know. Any other scan for an
  unknown number goes to `late_event`. Letting any scan create an item
  would quietly reopen archived items, which "Schema (increment 8)"
  rules out. Numbers come from the integrators for now; allocation is a
  later feature, and the S10 check runs before a scan is accepted.
- The new item's id is a uuidv7 carrying the birth event's time, so the
  item lands in that month's partition. The `item_number` row goes in
  first with `ON CONFLICT DO NOTHING` and only the numbers that went in get
  an item, so two batches creating one number at once make one item.
- A scan dated more than 30 days before the item that holds its number
  was created goes to `late_event` as well: it most likely belongs to the
  number's previous item. 30 days is longer than a device stays offline
  and far shorter than the 12-month reuse window.
- An item claims its number for 180 days after its birth event. A scan
  from later than that is for the number's next use: a birth event creates
  a new item, any other scan goes to `late_event` until one does.
  Otherwise a reused number's scans would land on the old item for as long
  as that stays in Postgres (no archive run yet, or a legal hold). 180
  days is longer than a return or a customs hold takes and well inside the
  12-month reuse window. A constant, like the 30 days, so every instance
  puts a scan on the same item.
- Clock skew: an `occurred_at` more than 10 minutes after `received_at` is
  clamped to `received_at`, and the device's time is kept in
  `device_occurred_at` for staff. Chosen over flagging (a second status
  rule) and over rejecting (the scan is lost until someone acts).
  `received_at` is when we first got the scan, so time in the queue
  isn't counted as skew.
- Events are inserted with `ON CONFLICT DO NOTHING` and only the rows that
  went in can move a status, so a retry or a duplicate in one batch
  writes nothing. Status moves only for a later event (time, then
  precedence) and never out of a terminal status. Item rows are locked in
  `(item_month, id)` order before the update, the same order in every
  batch, so concurrent batches can't deadlock.
- Scans that arrive before their birth scan (an offline device syncing
  out of order, or two batches on concurrent consumers) are not lost:
  when a birth scan creates an item, that number's `NO_ITEM` rows in
  `late_event` inside the 30-day window move onto the new timeline and
  can set its status. A transaction-scoped advisory lock per unknown
  number, taken in one order, makes the batch creating the item and a
  batch parking a scan for it see each other's work, whichever commits
  first. Numbers that already have an item take no lock. Chosen over a
  single active consumer, which wouldn't help scans that
  arrive early and caps throughput at one consumer.
- A scan naming a facility we don't have is rejected and handed back to
  the caller (the queue consumer dead-letters it). The rest of the batch
  is written.
- Batches are capped at 1000 scans. `tracking.ingest.scans` counts them by
  outcome (written, duplicate, late, rejected).
- Each batch takes up to one advisory lock per unknown number, and
  advisory locks live in Postgres's shared lock table
  (`max_locks_per_transaction` x connections, 6400 by default). Two scan
  consumers and one bag consumer per replica at 1000 each fit two
  replicas; past that, raise `max_locks_per_transaction` with the
  consumer count.
- Bags (decided): a bag is sealed once with a manifest of
  item numbers, and its code is never reused. One level, no bags in
  bags yet. A scan of the bag becomes a scan of each item in it, carrying
  the bag's id and the bag scan's source id, and goes through the same
  ingestion as any scan, so births, late events, adoption, dedup and
  status need nothing new. A bag scan can't be a birth event: items are
  announced or posted on their own.
- The manifest holds numbers, not item ids, since a bag can be sealed
  before its items are announced; expansion resolves them like any scan.
  A bag of thousands is expanded in chunks of 1000, each its own
  transaction. A failure part way leaves the earlier chunks written and
  the retry writes only the rest, since each chunk dedups per item.
- A bag scan that arrives before its manifest is held in
  `held_bag_scan` and expanded when the manifest arrives, chosen over
  parking it for staff. As with births, a per-bag advisory lock
  makes a closing and a scan of the same bag see each other: the scan
  either finds the bag or is held, and the closing expands what is held
  after it commits. The same closing sent again is a no-op that still
  expands anything left held; a different closing under a used code is a
  conflict for staff. `tracking.ingest.bags` counts closings and bag
  scans by outcome.
- A bag belongs to the API client that closed it (`bag.client_id`, null
  for our own sources), and only that client's scans of it land on its
  items. Otherwise anyone who learns a bag code could mark every parcel in
  it delivered. The endpoint refuses a scan of a bag someone else already
  closed, so the caller hears about it; ingestion checks again for one
  that slips past while the closing is in flight and parks it. A held scan
  whose bag turns out to be someone else's is dropped when the closing
  arrives. Our own sources carry no client and can scan any bag. Per-item
  writes aren't scoped yet: any client can still write to any number.
- Integrators send scans to `POST /api/v1/tracking/events`, up to 1000 a
  request, and get `202` once the broker has confirmed every one (`503`
  otherwise; a retry is safe). The request is all or nothing. Besides its
  shape, the endpoint checks the number, the offset and the facility code
  against the table, so the caller hears about an unknown facility
  instead of it being parked where only staff see it. The consumer's
  check stays for a facility removed in between.
- Every API client is the one source `INTEGRATOR`, so a client's own
  event id is scoped to the client, chosen over trusting client UUIDs: one integrator can't get another's scans dropped by
  reusing its ids. The source event id is a version 8 UUID, the event's
  time in the first 48 bits like a v7 (keeping the dedup index's inserts
  in time order) and a SHA-256 of client id and event id in the rest.
  Deterministic, so a retry dedups. The cost of the time prefix: the same
  id resent with another time is another scan, not a correction, and a
  closing resent with another `closedAt` is a conflict. Kept over a plain
  v5 knowing that.
- Integrators send bags too (decided). A bag scan is an
  event in `POST /api/v1/tracking/events` with `bag` in place of
  `number`, exactly one of the two, and never a birth type. A closing is
  `POST /api/v1/tracking/bags`, one per request with 1 to 10000 items.
  The endpoint answers `409` when the code was closed by another closing;
  that check is best effort, and a closing that loses a race to another
  is parked as a conflict. The same closing again is queued anyway, since
  it finishes expanding held scans if an earlier attempt stopped.

### Lookup

- The number is normalized (upper case, whitespace anywhere dropped,
  since labels print S10 in groups) and checked for S10 shape and check
  digit before any query, in ASCII only. A malformed number never reaches
  the database. Whether the public lookup also accepts legacy codes, for
  old labels still moving at cutover, is decided with the migration; the
  shapes can't be confused (legacy is 2 letters and 11 digits).
- Then one query: the newest `item_number` row for the code gives the
  item and its month, and the joins to `item`, `tracking_event` and
  `facility` follow. Only `GET /api/v1/tracking/{number}` itself is
  public, one path segment, so anything added under it later starts
  default-deny. Postgres prunes the partitions at run time, also on
  a generic prepared plan, so only that month's partitions are read
  (checked with `EXPLAIN ANALYZE`), and the timeline is an index-only
  scan. One round trip, no second query once the month is known.
- The response is codes, not text (status and event types as enum
  names), with each time in the event's local time and offset. Clients
  translate; the API stays language-neutral and cacheable.
- A Redis cache sits in front (see "Cache"), invalidated when an event is
  written. Its job is keeping Postgres flat under polling bursts; the
  indexed read is well under a millisecond with its pages cached, and
  1-3 ms cold (capacity-estimates.md).
- Responses carry an `ETag`, a hash of the body, so every replica and
  every refill of the same data gives the same tag, and an unchanged item
  answers `304` from the cache. `Cache-Control: no-cache`: clients and
  proxies may keep the answer but revalidate every time, since showing a
  status from a stale copy is what a tracking page mustn't do. The `304`
  keeps that cheap.
- Cache misses read the primary, not the standby: after an invalidation a
  lagging standby would put the old view back for the whole TTL. Numbers
  that don't exist are cached too, for 30-60 s and removed when the
  number is created, because labels are printed before the first scan.
  Concurrent misses on one key are coalesced.
- Integrators get a bulk status endpoint (on the order of 100 numbers per
  call), so platform polling costs one request where it would cost a
  hundred. Webhooks would remove polling entirely but are a separate
  outbound system (retries, signing, per-client backoff); they wait for a
  client asking for them.
- Rate limits per caller type (see "API conventions"): integrators get
  large per-client quotas, anonymous callers a strict per-IP one. Mobile
  carriers put many users behind one address (CGNAT), so the anonymous
  number is set with that in mind.

### International items

AWB handles international items as well as domestic ones, so the model
has to speak the UPU's language, not just ours.

- Identifier: S10 (above). Items arriving from abroad carry S10 numbers
  issued by other operators, with their country code (`...US`, `...DE`),
  not `RO`. So validation checks the S10 shape and check digit for any
  country, never assumes `RO`, and a lookup can find an item this system
  didn't issue. Some carriers use identifiers that aren't S10; the number
  type is stored with the number rather than assumed.
- Events: our domestic model stays our own and richer than the UPU's. At
  the edge, an adapter translates to and from the UPU event message
  standard, M40 EMSEVT (v3.0 as far as we know). It sits behind an
  app-owned interface like the queue does (see "Queue"), so the core model
  never carries UPU message types. If we end up integrating with the
  UPU's IPS (International Postal System), that adapter is where it
  goes; nothing is built for it until the partner list and the standard
  are in hand. Where one of our events means the same
  as an M40 event, it uses the same meaning and code.
- Stored with each event, so the mapping is possible later without
  guessing: event time with its time zone, a facility code for the place
  (the UPU has its own location codes; check their shape in the standard),
  and the event type.
- Not yet known, and needed before the event model is designed: the text
  of M40 itself (UPU technical standards are ordered from the UPU, not
  openly published), which operators we exchange with, how messages are
  transported (the UPU's EDI channel or something else), and which events
  we must send versus only receive. A UPU member operator gets these
  through its international relations side, so that is the likely source.

## Authorization

- Three roles to start: anonymous, customer, staff. Only anonymous is in
  use (the public lookup); customer and staff are built with the first
  endpoint that needs them.
- Writing scans (increment 9) is for machine clients only, through client
  credentials with a `tracking:write` scope checked by `@PreAuthorize`.
  A scope, not a role: integrators and devices are clients, not people,
  and nothing human writes scans yet, so the coarse roles stay deferred.
- Anonymous callers can track a package by its AWB number. They see the
  current status and the event timeline (event, time, place down to the
  office or county) and nothing personal: no names, addresses, phone
  numbers, signatures, contents or amounts. Signed-in owners get more
  later. Since the number alone opens the lookup and S10 numbers are
  guessable, the public endpoint has its own strict per-IP limit, and a
  number that doesn't exist answers like any other 404, same body (an
  existing item answers 200, so existence is public by design; the
  per-IP limit is the defence, not equal timing). Anonymous requests carry no session cookie, so they run on the
  stateless bearer chain and never create a session.
- Customers are natural persons or legal entities. Self-sign-up creates a
  natural person; a legal entity needs its own onboarding (backlog).
- Staff will follow the real hierarchy (central administration, branch,
  county, office manager, office worker). The model is role plus scope:
  the role says what you may do and a node in the organization tree says
  where. The tree lives in Postgres, since Keycloak Organizations can't
  nest (see "User accounts"). Not built yet; increment 8 must not make a
  choice that blocks it.
- Browser sessions authenticate on the ID token, so any role claim has to
  be mapped into the ID token as well as the access token. One converter
  serves both chains.
- Method security (`@PreAuthorize`) on top of a default-deny URL rule.
  On since the scan endpoint; a token's scopes are Spring's default
  `SCOPE_` authorities, no converter yet. The endpoint also wants a
  `client_id` claim, which Keycloak sets on client-credentials tokens
  only, so a person's token can't write even if a scope slipped into it.
  The scope is a default scope of the integrator client alone, never a
  realm default, or browser sessions would carry it too.

## API conventions

- Versioning: within `/api/v1` only additive changes (new endpoints, new
  optional fields). A breaking change is a `/api/v2` served next to v1,
  with `Deprecation` and `Sunset` headers on v1 until it is retired.
- Request bodies are records validated with `jakarta.validation`. A failed
  validation comes back as problem+json with an `errors` list (field and
  message), so a client can point at the field.
- API docs: springdoc-openapi 3.2.1 (the latest, built on Boot 4.2),
  pinned because springdoc publishes no compatibility matrix; a bump
  means reading its release notes against our Boot version. Served on
  the app's origin under one prefix, `/docs` (Swagger UI and the
  OpenAPI documents), public in both filter chains. Two groups:
  integrators (`/api/v1/tracking/**`, stable, with the client-credentials
  auth steps) and internal (`/api/**`), which the prod profile drops.
  Operations name the security scheme they need (`SecuritySchemes`); one
  that names none is public.
- Rate limits are keyed by who is calling: per IP for anonymous callers,
  per subject for signed-in users, per machine client for integrators,
  behind a per-IP flood guard (see "Security"). The numbers stay until a
  load test says otherwise. All limits live in one place in configuration
  (`app.rate-limit`, one capacity per bucket), so they can be changed
  without touching code. Large platform quotas come with the bulk
  endpoint.

## Testing

- Domain logic: plain unit tests, no Spring context.
- Every endpoint: at least one integration test against real Postgres
  through Testcontainers, covering success, 401/403, 404, validation
  failure and the rate limit.
- Slice tests (`@WebMvcTest`, `@JdbcTest`) only where a full-context
  test is too slow.
- Test data comes from migrations or builders, not shared mutable
  fixtures.
- The JaCoCo threshold is set after increment 8, once there is business
  code to measure.

## Disaster recovery

See [disaster-recovery.md](disaster-recovery.md).
