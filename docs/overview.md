# System overview

The whole system on one page. [architecture.md](architecture.md) is the
decision log: each section there says what was chosen and why, and
assumes you have seen this picture first. If you come from WAR files on
Tomcat, [how-it-works.md](how-it-works.md) is a gentler start.

## The pieces

```mermaid
flowchart LR
    Browser["Browser"] --> Edge["Caddy edge proxy<br/>port 80"]
    Edge -->|"/ (pages)"| Web["web<br/>the React app"]
    Edge -->|"/api, /oauth2, /logout"| App["app<br/>Spring Boot"]
    Edge -->|"/auth"| KC["Keycloak<br/>accounts and login pages"]
    App --> PG[("Postgres<br/>business data")]
    App --> Redis[("Redis<br/>sessions, rate limit")]
    App --> MQ[("RabbitMQ<br/>scan queue")]
    App -->|"checks tokens"| KC
    KC --> PG2[("Postgres<br/>Keycloak's own database")]
    App -.->|"traces"| Zipkin["Zipkin"]
    Prom["Prometheus"] -.->|"scrapes metrics"| App
    Grafana["Grafana"] --> Prom
```

Everything the browser talks to sits behind one address (the edge
proxy). That is on purpose: one origin means no CORS rules to maintain
and cookies behave simply. The app and Keycloak publish no ports of their
own, so nobody can reach them without going through the edge.
[infrastructure.md](infrastructure.md) has every container and port.

## One API request, start to finish

```mermaid
sequenceDiagram
    participant B as Browser
    participant E as Caddy
    participant A as app
    participant R as Redis
    participant P as Postgres
    B->>E: GET /api/v1/... with SESSION cookie
    E->>A: same request, plus the real client address
    A->>R: rate limit check for this address
    A->>R: load the session (who is this?)
    A->>P: query business data
    P-->>A: rows
    A-->>B: JSON, or problem+json if it failed
    Note over A: one access log line, metrics and a trace are written on the way
```

[backend.md](backend.md) follows the same request through the code.

## Ideas worth knowing before you read on

- **BFF (backend for frontend).** The browser never holds a token. After
  login, the app keeps the tokens in the session in Redis and gives the
  browser only an HttpOnly `SESSION` cookie. Script injected into the
  page can't steal what JavaScript can't read.
- **JWT.** The signed token Keycloak issues. Machine clients (other
  systems calling our API) send it as a bearer token and the app checks
  the signature, issuer and audience. No database lookup per request.
- **Why sessions live in Redis.** Any app instance must be able to serve
  any request, so no state sits in one instance's memory. That is what
  lets us run more instances later.
- **Rate limiting.** A counter per caller in Redis. Past the limit, the
  caller gets `429` and a `Retry-After`. It runs before authentication so
  a flood doesn't cost us token checks.
- **Observability.** Logs (what happened), metrics (how much, how fast)
  and traces (where the time went in one request), each with its own
  tool. A trace id ties the three together.
- **problem+json.** Every error, whoever produced it, has the same JSON
  shape, so the frontend and integrators parse one format.

## Words you will meet

| Term | Meaning |
|---|---|
| AWB | Airway bill, here the waybill: the record of one shipment and its number |
| Track and Trace | Looking up where a shipment is and where it has been |
| Judet | County (Romania has 41 plus Bucharest) |
| Sucursala | Branch: a group of counties, between the central administration and a county |
| Oficiu | Post office |
| Diriginte oficiu | Office manager |
| Muncitor oficiu | Office worker |
| Persoana fizica | Natural person, an individual customer |
| Persoana juridica | Legal entity, a company customer |

Code, schemas and API fields use the English names. The Romanian terms
live here and in the UI text only.
