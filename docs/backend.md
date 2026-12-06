# Backend

The Spring Boot app in `backend/`: what is in it, how a request moves
through it, how it is configured, and how to add to it. For why each piece
was chosen, follow the links into [architecture.md](architecture.md).

## Stack

- Java 25 and Spring Boot 4.2.0, built with the Maven wrapper
  (`backend/mvnw`, no local Maven needed).
- Spring MVC on embedded Tomcat, Spring Security as both an OAuth2
  resource server (bearer JWTs) and an OAuth2 client (the browser login),
  Spring Session on Redis, Spring AMQP for RabbitMQ (AMQP 0.9 through
  `spring-boot-starter-rabbitmq`; since Boot 4.2 `starter-amqp` means
  AMQP 1.0).
- Actuator with Micrometer: Prometheus metrics, and tracing through Brave
  to Zipkin.
- jOOQ over generated classes (no JPA) and Flyway, which runs
  the migrations in `src/main/resources/db/migration/` at startup
  (architecture.md, "Data"; "Migrations" below). Flyway's Postgres
  support is a separate dependency, `flyway-database-postgresql`;
  without it Flyway refuses to start against Postgres.

## Code map

```
backend/src/main/java/dev/simi/waybill/
  WaybillApplication.java      entry point
  api/
    MeController.java             GET /api/v1/me: echoes the caller's claims
  error/
    GlobalExceptionHandler.java   problem+json for errors raised inside Spring MVC
    ProblemDetailResponses.java   problem+json for errors written by filters (401, 403, 429)
    NotFoundException.java        throw it for a 404 with the same body as an unmapped route
    InvalidRequestException.java  throw it for a 400 with the errors list, for checks past @Valid
  logging/
    AccessLogFilter.java          one structured log line per finished request
  openapi/
    OpenApiConfig.java            the API's description and security schemes, /docs redirect
    SecuritySchemes.java          scheme names an operation can require
  security/
    SecurityConfig.java           the two filter chains and the filter order
    LoginClientConfig.java        the awb-web login client: iss check, end-session, PKCE,
                                  tokens kept in the session, the refresh client
    TokenRefreshFilter.java       refreshes a browser session's tokens before they expire
    RedisOidcSessionRegistry.java Keycloak session id -> our session ids, for back-channel logout
    UiLocalesAuthorizationRequestResolver.java
                                  hands ?lang= to Keycloak as ui_locales
    RateLimiter.java              fixed-window counters in Redis (one Lua script), the 429
    RateLimitFilter.java          per IP before auth: the flood guard, and /docs's own bucket
    CallerRateLimitFilter.java    per caller after auth: anonymous by IP, user by subject, integrator by client
    RateLimitProperties.java      app.rate-limit: the window and a capacity per bucket
  tracking/
    AwbNumber.java                a public tracking number: parse and normalize, sealed per format
    S10Number.java                UPU S10: shape, check digit, issuing our own
    InvalidAwbNumberException.java
                                  malformed input, rejected before any query
    EventType.java                what happened: smallint code, UPU code, resulting status, precedence
    TrackingStatus.java           an item's current status, which ones are terminal
    EventSource.java, FacilityKind.java, NumberKind.java
                                  the other smallint codes in the tracking tables
    TrackingController.java       GET /api/v1/tracking/{number}, public; 400 on a malformed number
    TrackingRepository.java       the lookup: one query, number -> item -> timeline
    TrackedItem.java              what the lookup reads; TrackingResponse.java, what it answers
    PartitionMaintenance.java     runs ensure_partitions at startup and hourly, publishes the gauge
    PartitionProperties.java      app.tracking.partitions.months-ahead
    Scan.java                     one scan as ingestion takes it; the clock-skew clamp
    ScanIngestion.java            writes a batch of scans: new items, events, status
    ScanRepository.java           its SQL, one statement per batch
    LateEventReason.java          why a scan went to late_event
    Unnest.java                   binds a batch as one array per column for jOOQ
    UuidV7.java                   uuidv7 ids made in Java, so a new item's month is known
    ScanPublisher.java            the app's seam in front of the broker
    ScanMessage.java              a scan on the queue, JSON, versioned by the message type
    BagClosingMessage.java, BagScanMessage.java
                                  a closing and a bag scan on the bag queue
    RabbitScanPublisher.java      publishes and waits for every confirm; also parks scans
    RabbitScanConsumer.java       batches off the queue into ScanIngestion, parks or retries
    RabbitBagConsumer.java        the bag queue into BagIngestion, one message at a time
    ScanQueueConfig.java          exchanges and queues, the batch listener's settings
    IngestProperties.java         app.tracking.ingest: batch size, prefetch, timeouts
    ScanEventsController.java     POST /api/v1/tracking/events and /bags, tracking:write; 202 once queued
    ScanEventsRequest.java        the events body, shape checked by bean validation
    BagClosingRequest.java        the closing body
    IntegratorEventIds.java       an integrator's own event id, scoped to its client
    BagIngestion.java             bag closings and bag scans, expanded onto the items in chunks
    BagRepository.java            its SQL: the bag, the manifest, held bag scans
    BagClosing.java, BagScan.java a sealed bag with its items; a scan of one
backend/src/main/resources/
  application.yml                 dev defaults; compose and the tests run on it
  application-prod.yml            what differs under SPRING_PROFILES_ACTIVE=prod
  db/migration/                   Flyway migrations, V<n>__<what>.sql, forward only
    V1__tracking_schema.sql       the tracking schema, ensure_partitions
    V2__tracking_ingestion.sql    late_event, device_occurred_at
    V3__tracking_bags.sql         bag, bag_item, held_bag_scan, late_event.bag_id
    V4__tracking_bag_owner.sql    client_id on bag and held_bag_scan
backend/src/generated/java/       jOOQ's classes (dev.simi.waybill.jooq), committed, see "Migrations"
backend/src/dev/db/seed/          dev data (R__ scripts), mounted by compose, never in the jar
backend/src/test/java/dev/simi/waybill/
                                  see testing.md
```

`security`, `error` and `logging` are infrastructure packages. Business
code will be package-by-feature (`dev.simi.waybill.tracking` first): a
feature's controller, service, repository and records together, and a
feature depends on infrastructure, never on another feature's internals.
`api` is a placeholder and moves into a feature package when `/me` gets
its own response record.

Classes are package-private unless another package needs them.
`AccessLogFilter` and `ProblemDetailResponses` are public only because
`security` uses them.

## How a request moves through the app

### Two ports

| Port | What | Who reaches it |
|---|---|---|
| 8080 | The API and the login endpoints | Only the edge proxy, and Keycloak for back-channel logout |
| 9000 | Actuator (`management.server.port`) | Only the compose network: Prometheus and the healthcheck |

Neither is published to the host. Boot runs the same security filter
chain on both ports, which is why the actuator rules use
`EndpointRequest`: it only matches requests that came in on 9000, so
`/actuator/...` on 8080 gets no free pass and answers 401.

### Which filter chain

`SecurityConfig` defines two chains. Every request goes through exactly
one of them:

```mermaid
flowchart TD
    R["Request"] --> Q1{"Authorization: Bearer ...?"}
    Q1 -->|"yes"| Bearer["Bearer chain<br/>stateless, validates the JWT"]
    Q1 -->|"no"| Q2{"Login path, or a<br/>SESSION cookie?"}
    Q2 -->|"yes"| Browser["Browser chain<br/>oauth2Login, Redis session, CSRF"]
    Q2 -->|"no"| Bearer
```

The login paths are `/oauth2/**`, `/login/oauth2/**`, `/logout` and
`/logout/connect/back-channel/**` (`browserRequest()` in `SecurityConfig`).
A bearer token always wins, so a machine client that happens to carry a
cookie stays stateless. Anonymous requests with no cookie land on the
bearer chain, which never creates a session.

### The filters, in order

Spring Security puts a dozen or so of its own filters in each chain. Ours
are placed between them, and these are the ones that matter when you read
a request's path:

| Step | Browser chain | Bearer chain |
|---|---|---|
| 1 | `AccessLogFilter` starts timing | same |
| 2 | `RateLimitFilter`: per IP; over the limit means `429`, nothing else runs | same |
| 3 | `CsrfFilter`: a write without a matching `X-XSRF-TOKEN` header means `403` | (CSRF off: no cookies, nothing to forge) |
| 4 | Logout, the login redirect and callback, back-channel logout | `BearerTokenAuthenticationFilter`: a bad token means `401` |
| 5 | `TokenRefreshFilter`: refreshes the tokens if they are about to expire | - |
| 5b | `CallerRateLimitFilter`: per caller, now that authentication knows who | same |
| 6 | `AuthorizationFilter`: no login means `401` | `AuthorizationFilter`: no valid token means `401`, except health, info and prometheus on 9000 |
| 7 | The controller | The controller |
| 8 | `AccessLogFilter` writes the line, whatever happened above | same |

`AccessLogFilter` sits outside `RateLimitFilter` on purpose, so a `429`
still gets logged. The rate limit sits before any authentication, so a
flood never costs a token check or a session lookup.

The session itself is read lazily. Spring Session wraps the request
before the security chain, but nothing goes to Redis until something asks
for the session, which on the browser chain is the security context
lookup.

### Where the error responses come from

| Status | Written by | Where |
|---|---|---|
| 401 | The authentication entry point: Spring's handler sets `WWW-Authenticate`, ours writes the body | `SecurityConfig` constructor |
| 403 | The access denied handler, the same way. Today only a missing or wrong CSRF token triggers it | `SecurityConfig` constructor |
| 429 | `RateLimitFilter`, with `Retry-After` | `security/RateLimitFilter.java` |
| 400, 404, 405, ... | Spring MVC's own handling, turned into problem+json by the base class | `GlobalExceptionHandler` (extends `ResponseEntityExceptionHandler`) |
| 500 | The catch-all: logs the exception, never echoes its message | `GlobalExceptionHandler.handleUnexpected` |

The first three run as servlet filters, outside Spring MVC, so they can't
return a `ProblemDetail` for a converter to write.
`ProblemDetailResponses.write()` writes the same shape by hand. The body
format and examples are in [api.md](api.md).

### The controller

```java
@GetMapping("/api/v1/me")
Map<String, Object> me(@AuthenticationPrincipal ClaimAccessor principal) { ... }
```

`ClaimAccessor` is the common interface of a bearer `Jwt` and a browser
session's `OidcUser`, so one method serves both kinds of caller. Code that
needs the caller's identity should take it the same way rather than
casting to one of them.

## Configuration

### application.yml

`application.yml` holds the dev values; compose and the tests run on it.
Anything that differs per environment is a required `${VAR}` placeholder
with no inline default. That is deliberate: a value is never silently
taken from a fallback buried in the file. The concrete values live in
exactly one place per way of running:

- compose: `.env`, copied from `.env.example`
- `mvnw verify`: the surefire `environmentVariables` block in
  `backend/pom.xml` (dummies; Testcontainers supplies the real
  connections)

A new required value goes into both, and into the `app` service's
`environment` in `docker-compose.yml`.

| Variable | Feeds | Notes |
|---|---|---|
| `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD` | `spring.datasource.*` | |
| `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD` | `spring.data.redis.*` | Timeouts are 500 ms, see "Rate limit" in [api.md](api.md) |
| `CACHE_REDIS_HOST`, `CACHE_REDIS_PORT`, `CACHE_REDIS_PASSWORD` | `app.tracking.lookup-cache.redis.*` | The lookup cache's own Redis, also 500 ms, see "Cache" in [architecture.md](architecture.md) |
| `RABBITMQ_HOST`, `RABBITMQ_PORT`, `RABBITMQ_USER`, `RABBITMQ_PASSWORD` | `spring.rabbitmq.*` | Connected and health-checked, unused |
| `KEYCLOAK_ISSUER_URI` | The expected `iss`, and the browser-facing Keycloak URLs | The public URL, `$PUBLIC_URL/auth/realms/awb-dev` |
| `KEYCLOAK_INTERNAL_URI` | Signing keys and the token endpoint | `http://keycloak:8080/auth/realms/awb-dev`, the compose network address |
| `KEYCLOAK_WEB_CLIENT_SECRET` | The `awb-web` login client | Must match the realm file |
| `ZIPKIN_ENDPOINT` | Trace export | |
| `RATE_LIMIT_WINDOW`, `RATE_LIMIT_FLOOD`, `RATE_LIMIT_DOCS`, `RATE_LIMIT_ANONYMOUS`, `RATE_LIMIT_USER`, `RATE_LIMIT_INTEGRATOR` | `app.rate-limit.*` under the prod profile only | Required there |

Why there are two Keycloak URLs, a public and an internal one, is in
[authentication.md](authentication.md).

Our own properties sit under `app.`:

| Property | Dev value | What |
|---|---|---|
| `app.login.end-session-uri` | Keycloak's logout endpoint | Where `POST /logout` sends the browser |
| `app.login.post-logout-redirect-uri` | `{baseUrl}/` | Where Keycloak sends it back |
| `app.login.sso-session-max-lifespan` | `10h` | TTL of the back-channel logout registry. Keep it equal to the realm's SSO Session Max |
| `app.login.refresh-failure-grace` | `30m` | How long a session survives Keycloak being unreachable |
| `app.rate-limit.window` | `10s` | One window length for every limit |
| `app.rate-limit.capacity.flood` | `200` | Per IP, before auth |
| `app.rate-limit.capacity.docs` | `100` | Per IP, `/docs` only |
| `app.rate-limit.capacity.anonymous` | `20` | Per IP, after auth found no caller |
| `app.rate-limit.capacity.user` | `20` | Per subject |
| `app.rate-limit.capacity.integrator` | `20` | Per client id |
| `app.tracking.partitions.months-ahead` | `3` | Months of tracking partitions kept ready past this one |

### Profiles

There are two. The dev defaults, which the tests use and compose asks
for with `SPRING_PROFILES_ACTIVE: default`, and `prod`, which layers
`application-prod.yml` on top. The image runs `prod` unless told
otherwise, so a deploy can't fall back to dev values by forgetting it. It holds only what differs: trace sampling at 10%, and a rate
limit that must come from the environment because there is no tested
number to ship. `ProdProfileTests` checks the values actually bind, since
a mistyped key is silently ignored.

## Conventions

- Package by feature, package-private by default (see "Code map").
- Records for request and response bodies and for
  `@ConfigurationProperties` (`RateLimitProperties`).
- Constructor injection. No field injection in main code.
- Errors are exceptions. Throw `ResponseStatusException` (or let
  validation fail) and the problem+json body follows. Never build an error
  body by hand in a controller; filters use `ProblemDetailResponses`.
- Comments say why, not what, in plain sentences. Longer reasoning goes in
  [architecture.md](architecture.md), not in the code.
- Formatting is spring-javaformat (Spring's style, tabs), checked on
  `verify`. `./mvnw spring-javaformat:apply` fixes it. It wraps long `//`
  comments badly, so wrap them yourself below about 90 columns.
- SpotBugs runs on `verify` and fails the build on a finding.
- SQL goes through jOOQ and the generated classes in
  `dev.simi.waybill.jooq` (`Tables.ITEM`, ...), so a wrong table, column or
  type is a compile error. Batches go through `Unnest`. Catalog queries
  with no generated types stay plain SQL on `JdbcClient`. `smallint`
  columns are written and read through the enums' `code()` and
  `fromCode()`, never ordinals.

## Migrations

Flyway runs `db/migration` at startup (architecture.md, "Data"). A new
change is a new `V<n>__<what>.sql`, followed by regenerating the jOOQ
classes (Docker needed, as for the tests) and committing them with the
migration:

```
./mvnw test -Dtest=JooqCodegenTests -Djooq.regenerate=true
```

Without that, `JooqCodegenTests` fails the build. Before the first production deploy
the migrations may still be edited, and Flyway then refuses to start on a
dev database that ran an old version (checksum mismatch). Reset it, which
also reruns the dev seed. Every migration so far builds the tracking
schema, so the whole history goes; the cache Redis keeps nothing on disk,
so a restart empties it:

```
docker compose exec -T postgres psql -U awb -d awb \
  -c "DROP SCHEMA tracking CASCADE" \
  -c "DELETE FROM flyway_schema_history"
docker compose restart cache-redis app
```

Tests always start from an empty database, so they never need this.

### Dev seed

`backend/src/dev/db/seed/R__tracking_seed.sql` holds the dev data: a
handful of facilities and nine items covering delivered, in transit,
failed delivery then a locker, returned, only announced, two items in one
bag scan, an outbound item delivered in Germany and an inbound Chinese
number held by customs. It is not in the jar; compose mounts it at
`/seed`, the surefire config points the tests at it.

Flyway reruns it whenever the file changes. It is idempotent: facilities
are upserted, and an item whose number exists is skipped, so changing an
existing item needs the reset above, which also clears the seed's
history row (a repeatable migration has no version). Items are
dated relative to the first run. The codes in it are the enums';
`SeedDataTests` checks them.

## Adding an endpoint

The pipeline gives most things to every new endpoint for free: the rate
limit, authentication, the access log line, request metrics tagged with
the route, a trace span, and problem+json for every framework error. What
is left to do:

1. Create or pick the feature package (`dev.simi.waybill.<feature>`), with
   the controller, service, repository and records in it,
   package-private.
2. Map the route under `/api/v1/`. The edge proxy already forwards
   `/api/*`. Within v1, changes are additive only (new endpoints, new
   optional fields); a breaking change is a `/api/v2` (architecture.md,
   "API conventions").
3. Every route requires a login session or a valid token unless a rule
   says otherwise. A public route, such as the anonymous tracking lookup,
   needs a `permitAll` rule on the bearer chain. None exists yet; the role
   design is in architecture.md, "Authorization".
4. Take request bodies as records with `jakarta.validation` annotations.
   The plan is a problem+json `errors` list naming each failing field; it
   is decided but not built, so the first endpoint with a body adds it.
5. Signal failures with exceptions, for example
   `throw new ResponseStatusException(HttpStatus.NOT_FOUND, "...")`.
6. Browser writes need the CSRF header. The SPA handles that, see
   [frontend.md](frontend.md).
7. Tests: an integration test against real containers covering success,
   401/403, 404, validation and the rate limit, plus plain unit tests for
   domain logic (architecture.md, "Testing"; [testing.md](testing.md)).
8. Document it in [api.md](api.md). Once springdoc-openapi is wired in
   (with the first increment 8 endpoint), the generated reference replaces
   most of that page.

## Parked scans

A scan the consumer can never write as sent lands on `tracking.scans.dead`
(architecture.md, "Queue"), and `tracking_ingest_parked_total` counts it.
Bag closings and bag scans land on `tracking.bags.dead` the same way and
go back to `tracking.bags.ingest`; a `bag-conflict` closing or a
`not-bag-owner` scan is not replayed but taken up with its sender. To deal with one:

1. Open the queue in the RabbitMQ UI (`127.0.0.1:15672`, Queues,
   `tracking.scans.dead`) and use Get messages with "Nack message requeue
   true" to read them without taking them off. `x-awb-park-reason` says
   why (`malformed`, `unknown-facility`, `unwritable`, `bag-conflict`,
   `not-bag-owner`) and
   `x-awb-park-detail` gives the error.
2. Fix the cause: add the missing facility, create the missing partition,
   or for a malformed scan ask its sender for a corrected one. A malformed
   message can't be fixed by replaying it.
3. Move them back with "Move messages" to `tracking.scans.ingest` (the
   shovel plugin, enabled in compose). Replaying is safe: anything already
   written is a duplicate and writes nothing. A scan that fails again is
   parked again.

Scans the broker parked on its own, past the delivery limit, carry no
`x-awb-park-reason`; their `x-death` header says `delivery_limit`. That
means the consumer died on them repeatedly, so look at the app's logs
before moving them back.



- In the stack: `docker compose up -d --build app`. There is no hot
  reload in compose; the tests (`./mvnw clean verify`) are the faster
  loop.
- The image (`backend/Dockerfile`): a JDK stage resolves dependencies
  before copying the source, so a code change doesn't download them again,
  then builds the jar and unpacks it into layers. The JRE stage runs as a
  non-root user, dependencies in their own layer (about 75 MB) and the
  application on top (about 30 KB), with `-XX:MaxRAMPercentage=75` because
  the JVM's default heap is a quarter of the container's memory. Both base
  images are pinned by digest.
- Health: the compose healthcheck calls `/actuator/health/liveness` on
  9000. Liveness and readiness have no dependencies on purpose; overall
  `/actuator/health` includes Postgres, Redis and RabbitMQ
  ([observability.md](observability.md)).
- Shutdown is graceful: Tomcat finishes the requests in flight first.
