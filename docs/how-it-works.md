# How it works, for a Java 8 and Tomcat developer

A short tour for someone who has built and deployed WAR files on Tomcat and
nothing else. No distributed systems background needed. Read this first,
then the [system overview](overview.md), which goes deeper, and
[architecture.md](architecture.md), which records why each choice was made.

## The short version

The app is still a Java web application on Tomcat. What changed is
everything around it:

- Tomcat is inside the app. We ship one jar that starts its own Tomcat,
  instead of a WAR dropped into a Tomcat we installed.
- The app keeps nothing in its own memory between requests. Anything it
  must remember (who is logged in, how many requests an address made) goes
  to Redis, so we can run two or ten copies of the app side by side.
- Login is not our code. A separate program, Keycloak, owns user accounts,
  passwords and the login pages.
- Everything runs in Docker containers, started together by
  `docker-compose.yml`.

## Old world to new world

```mermaid
flowchart LR
    subgraph OLD["Before: one Tomcat"]
        direction TB
        O1["Apache / nginx"] --> O2["Tomcat<br/>your WAR, sessions in memory"]
        O2 --> O3[("Database")]
    end
    subgraph NEW["Now: small containers, each with one job"]
        direction TB
        N1["Caddy"] --> N2["app x N<br/>jar with Tomcat inside"]
        N2 --> N3[("Postgres")]
        N2 --> N4[("Redis<br/>sessions")]
        N1 --> N5["Keycloak<br/>login"]
    end
```

| What you know | What it is here |
|---|---|
| WAR deployed to Tomcat | Spring Boot jar with Tomcat embedded, run in a Docker container |
| `web.xml`, servlet filters | Still servlet filters. Spring Security is a chain of them (`security/`) |
| `HttpSession` in Tomcat's memory | Same API, but stored in Redis (Spring Session) |
| Container-managed login, a users table | Keycloak. We never see or store a password |
| Connection pool in `context.xml` | HikariCP, configured in `application.yml` |
| `server.xml`, JVM flags in `setenv.sh` | `application.yml` plus environment variables in compose |
| Log files you grep | One JSON line per event, with a trace id, to the console |
| JMX, `catalina.out` | Actuator endpoints, Prometheus metrics, Grafana dashboards |
| Apache or nginx in front | Caddy, the only thing reachable from outside |
| Copy the WAR to the server | `docker compose up` builds and starts everything |

Java 25 and Spring Boot 4 are newer than what you know, but the code reads
the same way: controllers, services, filters. Records replace many getter
and setter classes.

## The pieces

```mermaid
flowchart LR
    Browser["Browser"] --> Caddy["Caddy<br/>front door"]
    Caddy --> Web["web<br/>the screens"]
    Caddy --> App["app<br/>Java, Tomcat inside"]
    Caddy --> KC["Keycloak<br/>users and login"]
    App --> PG[("Postgres<br/>business data")]
    App --> Redis[("Redis<br/>sessions, counters")]
    App --> MQ[("RabbitMQ<br/>message queue")]
```

One sentence each:

- **Caddy** is the front door, like Apache in front of Tomcat. It looks at
  the URL and passes the request on. Nothing else is reachable from
  outside, so there is one place to secure.
- **web** serves the React screens (HTML, JavaScript, CSS). It has no
  business logic.
- **app** is our Java code. It answers `/api/...` with JSON.
- **Keycloak** is a ready-made login server. It shows the sign in and
  register pages, checks passwords, sends the verification email.
- **Postgres** holds the business data (shipments, tracking events).
- **Redis** is a very fast key-value store in memory. We use it for
  logged-in sessions and for counting requests per caller.
- **RabbitMQ** is a message queue: one part drops a message in, another
  picks it up later. Scan events go through it: they are queued first and
  written to the database in batches, so a burst of scans doesn't hit
  the database one by one.
- **Zipkin, Prometheus, Grafana** are for watching the system: where the
  time goes in a request, how many requests, how fast, how many errors.

## Why Redis and not Tomcat's session memory

With one Tomcat, a session in memory is fine. With two copies of the app,
a user who logged in on copy A is a stranger on copy B, unless the load
balancer always sends them back to A ("sticky sessions"), and if A dies
they are logged out.

So the session lives in Redis, shared by every copy. Any copy can answer
any request. That is what "stateless" means here: the app's memory holds
nothing that another copy would need.

```mermaid
flowchart LR
    subgraph BAD["Sessions in each copy's memory"]
        direction TB
        U1["User"] --> A1["Copy A<br/>knows the user"]
        U1 -.->|"lands here by chance"| B1["Copy B<br/>knows nobody"]
    end
    subgraph GOOD["Sessions in Redis"]
        direction TB
        U2["User"] --> A2["Copy A"]
        U2 --> B2["Copy B"]
        A2 --> R[("Redis<br/>all sessions")]
        B2 --> R
    end
```

Rate limiting is the same idea. "20 requests per 10 seconds" has to be one
counter shared by all copies, or each copy would allow 20 and the real
limit would be 20 times the number of copies.

## One request, start to finish

1. The browser calls `GET /api/v1/me` with a `SESSION` cookie.
2. Caddy forwards it to the app and adds the real client address.
3. The first filter starts the access log entry for this request.
4. The rate limit filter asks Redis: has this address called too often?
   If yes, the answer is `429 Too Many Requests` and nothing else runs.
5. The security filter loads the session from Redis and finds who the user
   is. No session or token: `401`.
6. The controller runs, asks Postgres if it needs data, returns JSON.
7. The access log filter writes one line: method, path, status, time.

```mermaid
flowchart TD
    Req["Request arrives"] --> Log["Access log filter<br/>starts the log entry"]
    Log --> Rate{"Rate limit filter<br/>too many calls?"}
    Rate -->|"yes"| R429["429 Too Many Requests"]
    Rate -->|"no"| Auth{"Security filter<br/>session or token valid?"}
    Auth -->|"no"| R401["401 Unauthorized"]
    Auth -->|"yes"| Ctl["Controller<br/>reads Postgres, builds JSON"]
    Ctl --> Ok["200 + JSON"]
    R429 --> End["Access log line written"]
    R401 --> End
    Ok --> End
```

Any error, from any step, comes back in one JSON shape (`problem+json`),
so the screens and outside systems parse one format.

## Login in plain words

The browser never holds a password or a token.

1. The user clicks Sign in. The browser goes to Keycloak's login page,
   which looks like our app.
2. Keycloak checks the password and sends the browser back to the app with
   a one-time code.
3. The app exchanges that code with Keycloak for tokens. It keeps the
   tokens in the Redis session.
4. The browser only gets a `SESSION` cookie, marked HttpOnly so JavaScript
   cannot read it. A script injected into the page cannot steal it.

```mermaid
sequenceDiagram
    participant B as Browser
    participant A as app
    participant K as Keycloak
    participant R as Redis
    B->>A: click Sign in
    A-->>B: go to Keycloak
    B->>K: show login page, user types password
    K-->>B: back to the app with a one-time code
    B->>A: one-time code
    A->>K: swap the code for tokens
    A->>R: keep tokens in the session
    A-->>B: SESSION cookie only
```

This pattern is called a backend for frontend (BFF): the backend does the
login on the browser's behalf.

Other systems calling our API (a shop platform, say) have no browser. They
get a signed token from Keycloak and send it with each request. The app
checks the signature, with no database call.

## What is built and what is not

Built: the stack above, login and register, rate limiting, logging,
metrics, tracing, error format, CI.

Not built yet: the business itself. The next increment is Track and Trace
(look up a shipment by its AWB number and see its history). The queue and
caching come after that. [roadmap.md](roadmap.md) has the order.

## Where to look in the code

| You want | Look in |
|---|---|
| Filters, login, rate limit | `backend/src/main/java/.../security/` |
| Error format | `.../error/` |
| Access log | `.../logging/` |
| Settings | `backend/src/main/resources/application.yml` |
| Everything that runs | `docker-compose.yml` |
| Routing rules of the front door | `caddy/Caddyfile` |
| Users, login clients | `keycloak/realm-awb-dev.json` |
| The screens | `frontend/` |

To run it, follow the root [README.md](../README.md).

## Words you will meet

See "Words you will meet" in [overview.md](overview.md) for the Romanian
postal terms (AWB, judet, oficiu and so on).
