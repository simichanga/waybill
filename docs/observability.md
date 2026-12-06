# Observability

How to see what the backend is doing: logs, metrics and traces, and how
to follow one request through all three. The decisions are in
[architecture.md](architecture.md), "Observability" and "Access logging".

## The three signals

| Signal | Answers | Produced by | Where to look |
|---|---|---|---|
| Logs | What happened, in order | Every log call, as one JSON line on the console | `docker compose logs app` |
| Metrics | How many, how fast, how often it fails | Micrometer, scraped by Prometheus every 5 s | Grafana `http://localhost:3001`, Prometheus `http://localhost:9090` |
| Traces | Where the time went inside one request | Micrometer Tracing (Brave), exported to Zipkin | Zipkin `http://localhost:9411` |

A trace id ties them together: it is in every log line written during a
request and it is how Zipkin finds the trace.

```mermaid
flowchart LR
    App["app"] -->|"JSON lines on stdout"| Logs["docker compose logs"]
    App -->|"spans"| Zipkin["Zipkin :9411"]
    Prom["Prometheus :9090"] -->|"GET :9000/actuator/prometheus<br/>every 5 s"| App
    Grafana["Grafana :3001"] -->|"PromQL"| Prom
```

## Logs

Every line is JSON in Elastic Common Schema (ECS), Boot's built-in
structured logging, with no extra library. One access log line per
finished request comes from `AccessLogFilter`:

```json
{
  "@timestamp": "2026-11-13T13:40:30.332232319Z",
  "log": { "level": "INFO", "logger": "dev.simi.waybill.access" },
  "process": { "pid": 1, "thread": { "name": "http-nio-8080-exec-5" } },
  "service": { "name": "awb-backend", "version": "0.0.1-SNAPSHOT", "node": {} },
  "message": "request completed",
  "traceId": "6af7134e4de624f63c41197fa23fbdb1",
  "spanId": "8b55ff09923b5c4c",
  "http": { "method": "GET", "path": "/oauth2/authorization/keycloak", "status": 302, "duration_ms": 32 },
  "client": "anonymous",
  "ecs": { "version": "8.11" }
}
```

- `client` is the caller's subject (`sub`), or `anonymous`.
- `status` is the real one, including the rate limiter's `429`s, because
  the filter sits outside it. An exception escaping the chain is logged as
  `500`.
- `traceId` and `spanId` are in every line logged during the request,
  including library code.
- Requests to actuator on port 9000 are logged too: the `http-nio-9000`
  thread names. Prometheus scrapes every 5 seconds, so filter those out
  when reading.

Useful commands:

```
docker compose logs -f app                                  # follow
docker compose logs app --no-log-prefix | grep '"status":429'
docker compose logs app --no-log-prefix | grep <traceId>    # one request
docker compose logs app --no-log-prefix | grep '"level":"ERROR"'
```

Nothing ships the logs anywhere yet (no Loki or ELK); the JSON is ready
for it.

## Metrics

Prometheus scrapes `app:9000/actuator/prometheus` (`prometheus/prometheus.yml`).
Every endpoint gets request metrics with no code:

| Metric | What |
|---|---|
| `http_server_requests_seconds_count`, `_sum`, `_bucket` | Requests by `method`, `uri` (the route template), `status`, `outcome`. Histogram buckets are on, so percentiles work |
| `jvm_memory_used_bytes`, `jvm_*` | Heap, GC, threads |
| `ratelimit_redis_errors_total` | Rate limit checks skipped because Redis failed (`RateLimiter`) |
| `ratelimit_rejected_total` | Requests rejected, by `bucket` (`flood`, `docs`, `anonymous`, `user`, `integrator`) |
| `auth_refresh_errors_total` | Token refreshes that failed because Keycloak was unreachable (`TokenRefreshFilter`) |
| `tracking_partitions_months_ready` | Future months with tracking partitions in place (`PartitionMaintenance`). Below 2 means a month is about to have nowhere to write events. NaN until the first check |
| `tracking_partitions_check_failures_total` | Partition checks that failed, for example on a lock timeout |
| `tracking_ingest_scans_total` | Scans ingested, by `outcome`: `written`, `duplicate` (a retry or a repeat), `late` (to `late_event`), `rejected` (unknown facility) (`ScanIngestion`) |
| `tracking_ingest_bags_total` | Bag closings and bag scans, by `outcome`: `closed`, `duplicate` (the same closing again), `conflict` (another closing under a used code, needs a person), `held` (scan before its manifest), `expanded`, `rejected` (unknown facility, or a held scan the database refused), `not_owner` (a scan of a bag another client closed) (`BagIngestion`) |
| `tracking_ingest_parked_total` | Scans parked on `tracking.scans.dead` and bag messages on `tracking.bags.dead`, by `reason` (`malformed`, `unknown-facility`, `unwritable`, `bag-conflict`, `not-bag-owner`). Anything above zero needs a person (`RabbitScanConsumer`, `RabbitBagConsumer`) |
| `tracking_ingest_batch_size` | Scans per batch taken off the queue |
| `tracking_ingest_batch_seconds` | Time to write and ack a batch, retries included |
| `tracking_ingest_batch_retries_total` | Batch attempts that failed and are retried in place. Rising steadily means a consumer is stuck: the database away, or an unclassified failure |
| `tracking_ingest_bags_retries_total` | The same for bag messages (`RabbitBagConsumer`) |
| `tracking_lookup_cache_total` | Lookups by `result`: `hit`, `unknown_hit` (a cached "no such item"), `miss` (read Postgres), `coalesced` (waited for another lookup's read) (`LookupCache`) |
| `tracking_lookup_cache_errors_total` | Cache operations skipped because the cache Redis failed, by `operation` (`read`, `fill`, `invalidate`). Lookups still answer from Postgres; a lost `invalidate` leaves an old answer for up to the 5 minute TTL |
| `tracking_lookup_cache_invalidations_total` | Numbers dropped from the cache after a scan changed them |
| `tracking_lookup_cache_fills_skipped_total` | Misses not written back because a scan changed the number while it was read. Occasional is normal |
| `spring_security_filterchains_*` | Time spent in the security filters |

A request rejected before routing (a `401`, a `429`) is counted with
`uri="UNKNOWN"`, because Spring Security answers before Spring MVC knows
the route. Expected, not a bug.

The Grafana dashboard "Waybill Backend" (`grafana/dashboards/awb-backend.json`,
provisioned at startup) has a general row:

| Panel | Query |
|---|---|
| Request rate | `sum by (uri) (rate(http_server_requests_seconds_count[1m]))` |
| p95 latency | `histogram_quantile(0.95, sum by (le, uri) (rate(http_server_requests_seconds_bucket[1m])))` |
| Error rate (4xx/5xx) | `sum by (uri, outcome) (rate(http_server_requests_seconds_count{outcome=~"CLIENT_ERROR\|SERVER_ERROR"}[1m]))` |
| JVM heap used | `jvm_memory_used_bytes{area="heap"}` |

and a Track and Trace row, all on the lookup route
(`uri="/api/v1/tracking/{number}"`):

| Panel | What it shows |
|---|---|
| Lookups by status | Lookup rate split by HTTP status |
| Lookup latency | p95 and p99 |
| Lookups not found (share) | 404s over all lookups, 5 minute window. A jump with steady traffic can mean enumeration, or labels printed before their first scan |
| Rate limit rejections | `ratelimit_rejected_total` by bucket |
| Partition months ready | `min(tracking_partitions_months_ready)`: red below 2, orange at 2 |

To add a panel, edit it in Grafana, export the dashboard JSON and replace
the file; provisioned dashboards are reloaded from disk. Prometheus's own
page `/targets` shows whether the scrape works: if the target is down,
every panel is simply empty. A `curl` of `/actuator/prometheus` isn't
the same check, since it sends `Accept: */*` and Prometheus doesn't.

New metrics: inject `MeterRegistry` and register a `Counter` or `Timer`
with a dotted name (`auth.refresh.errors`); Prometheus shows it with
underscores and a `_total` suffix for counters.

## Traces

Every request is traced; dev samples 100%, the prod profile 10%. A
bearer call to `/api/v1/me`, for example, shows these spans in Zipkin:
`http get /api/v1/me`, `security filterchain before`, `incr` and `pexpire`
(the rate limit's Redis calls), `authenticate bearertoken`, `authorize
request`, `secured request` and `security filterchain after`. A browser
request shows its session reads (`hgetall` and friends) instead of the
token check. Zipkin keeps traces in memory only, so they
are gone when it restarts, and it runs out of heap after about a day
(roadmap backlog); `docker compose up -d zipkin` brings it back.

## Health

On port 9000, internal only ([api.md](api.md), "Actuator"):

| Endpoint | Includes | Use it for |
|---|---|---|
| `/actuator/health/liveness` | Nothing but the process | "Restart me". The compose healthcheck uses it |
| `/actuator/health/readiness` | Nothing but the app's own state | "Send me traffic", for a future orchestrator |
| `/actuator/health` | Postgres, Redis, RabbitMQ, disk | Seeing at a glance what is down |

Liveness and readiness leave the shared dependencies out on purpose: one
Redis blip would otherwise mark every instance unready at once, a full
outage. The overall endpoint includes them and goes `503` when one is
down. Details (versions, paths) are never shown.

```
docker compose exec prometheus wget -qO- http://app:9000/actuator/health
```

## Following one request

The routine for "what happened to my request":

1. Make the request, for example sign in at `http://localhost/`, or call
   the API with curl ([api.md](api.md)).
2. Find its access log line: `docker compose logs app --no-log-prefix |
   grep '"path":"/api/v1/me"' | tail -1`. Note the `status`,
   `duration_ms` and `traceId`.
3. Paste the trace id into Zipkin's search (top right). The spans show
   where the time went, Redis calls included.
4. Grep the logs for the trace id to see everything logged during that
   request, warnings and errors included.
5. In Grafana, the "AWB Backend" dashboard shows the request in the rate
   panel within a few seconds, and in the latency and error panels if it
   was slow or failed.

A `500`'s response body never contains the error. The server log has the
exception with the same trace id.

## Not built yet

- Alerting: Prometheus and Grafana exist, Alertmanager doesn't.
  `auth_refresh_errors_total` rising and `tracking_partitions_months_ready`
  below 2 are the first obvious alerts.
- Log aggregation.
- The git commit in `/actuator/info`; it needs CI to pass the revision
  into the image build (increment 11).
