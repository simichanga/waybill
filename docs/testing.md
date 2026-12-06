# Testing and CI

What the tests cover, how to run them, the quality gates that run with
them, and what CI does. The conventions for new tests are in
[architecture.md](architecture.md), "Testing".

## Backend

```
cd backend
./mvnw clean verify
```

Needs Docker running: the integration tests start real Postgres, Redis,
RabbitMQ and Keycloak containers through Testcontainers. Expect a few
minutes, most of it Keycloak starting.

Besides the tests, `verify` runs the quality gates:

| Step | What | When it fails |
|---|---|---|
| Unit and integration tests | JUnit 5, Surefire | A test fails |
| Formatting | spring-javaformat validate | Code isn't formatted. `./mvnw spring-javaformat:apply` fixes it |
| SpotBugs | Static analysis at the default threshold | Any finding |
| JaCoCo | Coverage report in `backend/target/site/jacoco/index.html` | Never, there is no threshold yet |
| CycloneDX | The dependency SBOM, packed into the jar at `META-INF/sbom/` | Never; CI scans it afterwards |

Formatting runs on `verify`, not on `package`, so the Docker image build
(`package -DskipTests`) never fails on it.

### The tests

`backend/src/test/java/dev/simi/waybill/`:

| Test | Kind | Covers |
|---|---|---|
| `WaybillApplicationTests` | Full app on a random port, real containers | Health per component; actuator only on the management port; `401` with no token or a token for another client; `200` with a service and a user token; problem+json `404` and `405`; the RFC 9728 document and forwarded host; the `429` and keying on the forwarded address; the login redirect's language; browser login, session, logout; back-channel logout, and rejecting a forged logout token; token refresh and a refused refresh; tokens kept in the session; a failed login landing on the SPA; anonymous requests creating no session; an integrator limited per client; `/docs` not held to the API limit; the API reference public with or without a session, and `/docs` redirecting to it |
| `ProdProfileTests` | Second app context with `prod` | The prod values actually bind; only the integrators API group |
| `DatabaseTests` | App context, real Postgres | Flyway runs at startup; the database is Postgres 18 with `uuidv7()` |
| `GlobalExceptionHandlerTest` | Unit | A bug becomes a generic `500` without leaking its message; security exceptions are rethrown |
| `ProblemDetailResponsesTest` | Unit | The exact problem+json shape the filters write |
| `AccessLogFilterTest` | Unit | The logged status: normal, an escaped exception as `500`, an already committed response |
| `RateLimiterTest` | Unit, mocked Redis | Under and over capacity, `Retry-After` from the time left, key names, Redis down fails open and is counted, the 429 body |
| `RateLimitFilterTest` | Unit, mocked limiter | Which bucket and key: the flood guard, `/docs`'s own, exemptions, anonymous by IP, integrators by client, people by subject |
| `TrackingSchemaTests` | App context, real Postgres | `V1`'s invariants: partitions exist with their storage options and no default; month checks; the dedup key, also across a bag scan; no partition is an error; `ensure_partitions` idempotent and safe from two sessions; the timeline is an index-only scan; the app's startup check fills the gauge |
| `TrackingLookupTests` | Full app on a random port, real containers, no Keycloak | The public lookup over HTTP against the seed: status and timeline, local times, normalized input, `400` saying why, an unknown number answering like an unknown path, no session, a stale cookie, the `429`, and the operation in the integrators reference |
| `SeedDataTests` | App context, real Postgres | The dev seed against the enums: numbers are valid S10, each item's status follows from its events, the bag scan spans two items, rerunning it changes nothing. Seeded items only: `ZZ` numbers belong to other tests |
| `ScanIngestionTest` | Plain unit test | Ingestion's rules before SQL: the clock-skew clamp, which scan creates an item, how long an item claims its number, the latest event per item, uuidv7 layout |
| `ScanIngestionTests` | App context, real Postgres | Ingestion end to end, read back through the lookup: birth events create items, later scans move the status and late ones don't, precedence on a tie, retries and in-batch duplicates write nothing, terminal statuses stay, unknown numbers and scans from before the item go to `late_event`, the clamp, unknown facilities rejected alone, two batches creating one number, a reused number starting a new item while its other scans wait for the new birth scan, scans that beat their birth scan adopted (also from a concurrent batch), a failed batch leaving nothing, the batch cap |
| `ScanQueueTests` | App context, real Postgres and RabbitMQ | Through the broker: published scans ingested, a repeat written once, unknown facility, database refusal, malformed and unknown-type messages parked with their reason while the rest are written, the queues being quorum queues that dead-letter at least once |
| `RabbitScanConsumerTest` | Plain unit test, mocks | The database away: the batch retried in place and acked only once written; a shutdown mid-retry hands it back |
| `BagIngestionTests` | App context, real Postgres | Bags end to end: a bag scan on every item with the bag's id, a repeat writing nothing, a scan before its manifest held then expanded, the same closing a duplicate and another a conflict, an item announced after its bag scan keeping the bag, a large bag in chunks and resent, a manifest listing an item twice, a closing racing a scan, another client's scan of a bag written nowhere and dropped from held when the owner closes, unknown facility, no birth type |
| `BagIngestionTest` | Plain unit test, mocks | A held scan the database refuses stays held and the closing stands, who may scan which bag, a client id only on integrator events |
| `BagQueueTests` | App context, real Postgres and RabbitMQ | Through the bag queue: a closing and a bag scan reach every item; a conflicting closing, an unknown facility, a database refusal, a birth-type bag scan, a bad manifest number and a wrong message type parked whole with their reason |
| `RabbitBagConsumerTest` | Plain unit test, mocks | The database away: the bag retried in place and acked once written; a shutdown mid-retry hands it back |
| `ScanEventsTests` | App context, real Postgres and RabbitMQ, mock tokens | The write endpoints: scans and bag scans reach the timeline with their offset, retries dedup, ids per client, every invalid field named, number or bag but not both, a closing again accepted and another one a `409`, a scan of another client's bag refused, the scope checked before the body for both paths, no person's token |
| `ScanEventsControllerTest` | Plain unit test | The broker not confirming becomes a `503` with `Retry-After` |
| `IntegratorEventIdsTest` | Plain unit test | Integrator ids: deterministic, per client, client and id not running together, version 8 carrying the time |
| `JooqCodegenTests` | App context, real Postgres | The committed jOOQ classes match what the migrations build; with `-Djooq.regenerate=true` it rewrites them (backend.md, "Migrations") |
| `PartitionMaintenanceTest` | Unit, mocked database | A failed partition check is counted, doesn't escape, and leaves the gauge empty |
| `TrackingCodesTest` | Unit | The enums' smallint codes are unique and round-trip; precedence and UPU codes are unique |
| `S10NumberTest` | Unit | S10 check digit including the 10 and 11 cases; case and whitespace forgiven, nothing else; other operators' numbers; legacy codes, non-ASCII digits and overlong input rejected |
| `TokenRefreshFilterTest` | Unit, mocked Keycloak | Refused refresh ends the session; Keycloak unreachable keeps it within the grace and ends it after; one attempt per backoff |

The pattern: the integration test proves the happy paths and the
security rules against the real thing; unit tests with mocks cover the
failure branches that are awkward to trigger for real (Redis down,
Keycloak misbehaving).

How the integration tests are wired:

- `TestcontainersConfiguration` starts Postgres, RabbitMQ and Redis with
  `@ServiceConnection`, which points Spring at them. The image versions
  come from the surefire `environmentVariables` in `backend/pom.xml` and
  must match `docker-compose.yml`.
- Keycloak has no service connection, so it is a `@Container` field plus
  `@DynamicPropertySource` that sets both Keycloak URLs to the container.
  It runs the stock image with the same realm file compose uses. The realm
  names our theme, which the stock image doesn't have, so Keycloak falls
  back to its own pages, and the login test fills in that form.
- The other required variables (`DB_HOST` and so on) are dummies in the
  same surefire block, only there so the properties bind.
- `SPRING_FLYWAY_LOCATIONS` in that block adds the dev seed, so the
  integration tests run against the same data as compose.
- All tests share one Redis and one source address, so each test flushes
  Redis first, or the rate limit would carry over between tests.

### Writing a new test

From architecture.md, "Testing", which applies from increment 8 on:

- Domain logic: plain unit tests, no Spring context.
- Every endpoint: at least one integration test against real Postgres,
  covering success, `401`/`403`, `404`, validation failure and the rate
  limit.
- Slice tests (`@WebMvcTest` and the like) only where a full context is
  too slow.
- Test data from migrations or builders, never shared mutable fixtures.
- The coverage threshold is set after increment 8, once there is business
  code to measure.

## Frontend and Keycloak theme

No unit tests yet; the tools for them are decided (Vitest, Testing
Library, MSW, Playwright, axe) and arrive with the first real screen. What
runs today, in each of `frontend/`, `keycloak/theme/` and `docs/site/`:

| Command | Checks |
|---|---|
| `npm run lint` | oxlint (not in `docs/site/`) |
| `npm run build` | `tsc -b` type-checks, then Vite bundles. In `docs/site/`, the site build, which fails on a dead link |
| `npm audit` | Known vulnerabilities, high and critical |

The login flows are checked end to end by the backend integration tests
(over HTTP) and, so far, by Playwright scripts kept outside the repo.
Moving those into the repo and CI is part of the decided frontend
testing.

## CI

`.github/workflows/ci.yml` runs on every push to `master` and on pull
requests. Four jobs, in parallel:

| Job | Steps |
|---|---|
| `verify` | JDK 25, `./mvnw -B clean verify`, then Trivy scans the SBOM and fails on HIGH or CRITICAL CVEs that have a fix |
| `frontend` | Node 24, `npm ci`, lint, build, `npm audit --omit=dev --audit-level=high` |
| `keycloak-theme` | Node 24, `npm ci`, lint, build the theme jar (the runner has Maven), audit |
| `docs` | Node 24, `npm ci`, build the site (the link check), full `npm audit` |

Trivy runs as an image pinned by digest rather than through a marketplace
action, so a moved tag can't change what runs. The frontend audits skip
dev dependencies because only what ships to the browser matters there;
the docs audit doesn't, because the docs tooling is what developers run.

The repository isn't on GitHub yet, so the workflow has only run locally
through [act](https://github.com/nektos/act); the command is in the root
README, "Run CI locally". The first real push is the final check.

Not in CI yet: building the Docker images and scanning their OS packages
(increment 11), and end-to-end browser tests.
