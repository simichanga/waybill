# API reference

Every route the stack serves today, how to authenticate, what errors look
like and how the rate limit behaves. The examples are real responses from
the dev stack, with the host shortened to `localhost`, only the headers
that matter, and long JSON laid out for reading.

The generated reference is at `/docs` on the same origin
(`http://localhost/docs`): springdoc-openapi's Swagger UI, built from the
code, in two groups. **Integrators** covers Track and Trace
(`/api/v1/tracking/**`) and is the only group under the prod profile;
**Internal** covers all of `/api/**` and exists outside prod. The raw
OpenAPI 3.1 documents are `/docs/openapi/integrators` and
`/docs/openapi/internal`. "Authorize" in the UI takes a bearer token or
runs the client-credentials flow against Keycloak.

This page is the hand-written companion: authentication, errors, the rate
limit and the routes springdoc doesn't cover (login, actuator). Endpoint
details live in the generated reference, so an endpoint only needs an
entry here when there is something to explain beyond it.

## Basics

- **One origin.** The SPA, the API and Keycloak are all behind the edge
  proxy at `PUBLIC_URL` (`http://localhost` by default). There is no CORS
  configuration because there is no second origin.
- **Versioning.** Business endpoints live under `/api/v1`. Within v1,
  changes are additive only: new endpoints, new optional fields. A breaking
  change becomes `/api/v2`, served next to v1, with `Deprecation` and
  `Sunset` headers on v1 until it is retired.
- **JSON** in and out. Errors are `application/problem+json`.
- **Plain HTTP** in dev. TLS is on the hardening backlog.

## Authentication

Every route needs a caller unless this page says otherwise. There are two
kinds of caller, and the app picks the filter chain by what the request
carries ([backend.md](backend.md), "Which filter chain"):

| Caller | Sends | Notes |
|---|---|---|
| Browser (the SPA) | The `SESSION` cookie, set by the login flow below | Writes also need `X-XSRF-TOKEN`. The browser never sees a token |
| Machine client (integrator, script, test) | `Authorization: Bearer <access token>` | The token must be issued by the awb-dev realm for the audience `awb-backend` |

A bearer token always wins over a cookie. How the login and the tokens
work is in [authentication.md](authentication.md).

### Getting a token by hand

The dev realm has a confidential client for this, `awb-backend`, with a
throwaway secret committed on purpose:

```
TOKEN=$(curl -s -X POST http://localhost/auth/realms/awb-dev/protocol/openid-connect/token \
  -d grant_type=client_credentials -d client_id=awb-backend -d client_secret=awb-backend-dev-secret \
  | grep -o '"access_token":"[^"]*"' | cut -d'"' -f4)

curl localhost/api/v1/me -H "Authorization: Bearer $TOKEN"
```

That is a service account token. For a token of the seeded test user,
replace the grant with
`-d grant_type=password -d username=test-user@example.com -d password=test-user-dev-password`.
The password grant is on for `awb-backend` only so tests and manual checks
work without a browser; real logins never use it, and a non-dev realm must
turn it off.

Access tokens from `awb-backend` live 5 minutes (the realm default).

Sending scans needs the `tracking:write` scope, which only
`awb-integrator-dev` (secret `awb-integrator-dev-secret`) gets. Same
command with that client id and secret.

### CSRF, for cookie requests

Requests authenticated by the `SESSION` cookie are open to cross-site
request forgery, so every write (`POST`, `PUT`, `PATCH`, `DELETE`) on the
browser chain must carry the CSRF token. Spring sets it in a cookie that
JavaScript can read, and the request echoes it in a header:

| Cookie | Header |
|---|---|
| `XSRF-TOKEN` | `X-XSRF-TOKEN: <the cookie's value>` |

A write without it gets `403`. Bearer requests don't need it: nothing
attaches a bearer token automatically, so there is nothing to forge.

## Endpoints

### GET /api/v1/tracking/{number}

Public: no token, no session, nothing personal in the answer. The full
schema is in the generated reference (`/docs`, Integrators group). What it
doesn't say:

- The number is normalized first: case and whitespace anywhere are
  ignored (`pa 100 000 017 ro` works), anything else isn't. Only UPU S10
  for now.
- `status` and event `type` are stable codes (`DELIVERED`, `POSTED`), not
  text. Clients translate them; new codes can appear within v1.
- Times are the local time where the event happened, with its offset
  (`+08:00` for a scan in China). `statusAt` is the time of the event that
  set the status, in the same form.
- Events are oldest first. `facility` is absent when the place isn't
  known (an electronic announcement, a delivery abroad); `county` is
  absent outside Romania.
- A malformed number is a `400` whose `detail` says what is wrong (a
  mistyped digit usually breaks the check digit). An unknown but valid
  number is the same `404` as an unknown path.
- Answers carry an `ETag` and `Cache-Control: no-cache`. Send the tag
  back in `If-None-Match` when polling: an unchanged item is a `304` with
  no body. A scan shows in the lookup once it is written, cache or not.

```
$ curl -s localhost/api/v1/tracking/RB200000010CN
{"number":"RB200000010CN","status":"IN_CUSTOMS",
 "statusAt":"2026-11-23T19:18:32.857+02:00",
 "events":[
  {"type":"POSTED","occurredAt":"2026-11-17T17:18:32.857+08:00"},
  {"type":"ARRIVED_AT_OUTWARD_EXCHANGE","occurredAt":"2026-11-18T13:18:32.857+08:00",
   "facility":{"name":"Exchange office, China","country":"CN"}},
  ...
  {"type":"HANDED_TO_CUSTOMS","occurredAt":"2026-11-23T19:18:32.857+02:00",
   "facility":{"name":"Bucharest International Exchange","county":"RO-B","country":"RO"}}]}
```

### POST /api/v1/tracking/events

Sends scans, for machine clients only: a client-credentials token with the
`tracking:write` scope. The schema is in the generated reference (`/docs`,
Integrators group). What it doesn't say:

- Up to 1000 scans per request, of any items or bags. All or nothing: one invalid
  scan rejects the request with a `400` whose `errors` list names each
  bad field (`events[2].facility`). Shape is checked first, then the
  number's check digit, the offset and the facility code.
- `202` means every scan is held durably by the queue, not yet written.
  It shows in the lookup a moment later. A `503` means some may not have
  been queued; send the same request again.
- `eventId` is the client's own id for the scan, unique per client.
  Sending a scan again with the same `eventId` and `occurredAt` writes
  nothing, so any failed request can be retried as is. The same
  `eventId` with another time is a different scan.
- `occurredAt` is the local time with its offset, kept as sent: the lookup
  shows the scan in that time.
- Only a birth scan (`ANNOUNCED_ELECTRONICALLY`, `POSTED`) creates an item.
  Other scans for an unknown number are held for 30 days and attached if
  its birth scan arrives; the request is still a `202`.
- A scan of a whole bag gives `bag` (the code it was closed under) in
  place of `number`; each event has exactly one of the two. It lands on
  every item in the bag. Sent before the bag's closing, it is held and
  applied when the closing arrives. A bag scan can't be a birth scan.
- A token without the scope, or a person's token, gets `403` with
  `error="insufficient_scope"` in `WWW-Authenticate`.

```
$ curl -s -w '%{http_code}' localhost/api/v1/tracking/events -H "Authorization: Bearer $TOKEN"     -H 'Content-Type: application/json' -d '{"events":[{"eventId":"scan-1",
    "number":"ZY000000252RO","type":"POSTED","occurredAt":"2026-11-26T16:39:21+02:00",
    "facility":"RO-B-SC"}]}'
202
```

### POST /api/v1/tracking/bags

Closes a bag: its code and the items sealed in it, for the same clients
and scope as scans.

- One closing per request, 1 to 10000 items (an item listed twice is held
  once). Bad numbers come back as `items[3]` in the `errors` list, at most
  100 of them; `closedAt` and `facility` are checked like a scan's.
- A code is closed once. Sending the same closing again (same `eventId`
  and `closedAt`) is a `202` and changes nothing. A different closing
  under a used code is a `409`. Two different closings sent at the same
  moment can both get a `202`; the later one is then set aside for staff.
- `202` and `503` mean what they do for scans.

```
$ curl -s -w '%{http_code}' localhost/api/v1/tracking/bags -H "Authorization: Bearer $TOKEN" \
    -H 'Content-Type: application/json' -d '{"eventId":"close-1","code":"SACK-0042",
    "closedAt":"2026-11-26T16:30:00+02:00","facility":"RO-B-SC","items":["ZY000000252RO"]}'
202
```

### GET /api/v1/me

Who the caller is. Returns the subject, the issuer and every claim of the
token: the access token for a bearer caller, the ID token for a browser
session. A diagnostic: it echoes all claims, which gets trimmed before
real users (roadmap backlog).

| | |
|---|---|
| Auth | Session or bearer token |
| 200 | The caller, below |
| 401 | No session or token, or an invalid token |
| 429 | Rate limited |

```
$ curl -s localhost/api/v1/me -H "Authorization: Bearer $TOKEN"
```

```json
{
  "subject": "dd481d7e-1609-4262-9e93-589425d3fade",
  "issuer": "http://localhost/auth/realms/awb-dev",
  "claims": {
    "sub": "dd481d7e-1609-4262-9e93-589425d3fade",
    "iss": "http://localhost/auth/realms/awb-dev",
    "aud": ["awb-backend", "account"],
    "azp": "awb-backend",
    "client_id": "awb-backend",
    "preferred_username": "service-account-awb-backend",
    "typ": "Bearer",
    "scope": "email profile",
    "email_verified": false,
    "realm_access": { "roles": ["offline_access", "uma_authorization", "default-roles-awb-dev"] },
    "resource_access": { "account": { "roles": ["manage-account", "manage-account-links", "view-profile"] } },
    "acr": "1",
    "clientHost": "172.18.0.1",
    "clientAddress": "172.18.0.1",
    "iat": "2026-11-13T13:39:59Z",
    "exp": "2026-11-13T13:44:59Z",
    "jti": "trrtcc:86ec4776-ff00-e4df-ea0e-7ea209017753"
  }
}
```

For a signed-in browser the claims are the ID token's: `name`,
`given_name`, `family_name`, `email`, `email_verified`, `sid` and so on.
That is what the SPA shows on its signed-in page.

### GET /.well-known/oauth-protected-resource

The RFC 9728 metadata document, open to anyone. Every `401` links to it in
`WWW-Authenticate`, so a client can discover which authorization server to
get a token from.

```json
{
  "resource": "http://localhost",
  "bearer_methods_supported": ["header"],
  "tls_client_certificate_bound_access_tokens": false,
  "authorization_servers": ["http://localhost/auth/realms/awb-dev"]
}
```

## Login endpoints (browser only)

These drive the browser login. They are navigations and redirects, not
JSON APIs, and the SPA only ever links to the first and posts to `/logout`.
The full flow, step by step, is in [authentication.md](authentication.md).

| Route | What happens |
|---|---|
| `GET /oauth2/authorization/keycloak?lang=ro\|en` | Starts the login: creates the session, then `302` to Keycloak's login page in that language. Any other `lang` is dropped |
| `GET /login/oauth2/code/keycloak?code=...&state=...` | Keycloak sends the browser back here. The app swaps the code for tokens and redirects to `/`, or to `/?login_error` if it failed |
| `POST /logout` | Needs `X-XSRF-TOKEN`. Ends our session, then `302` to Keycloak's logout, which ends its session and redirects back to `/` |
| `POST /logout/connect/back-channel/keycloak` | Keycloak calls this directly on `app:8080` when a session ends on its side. Not routed by the edge, exempt from the rate limit |

## Actuator (internal only)

On the management port 9000, which only the compose network reaches. Not
behind the edge; on port 8080 these paths answer `401`.

| Route | What | Auth |
|---|---|---|
| `/actuator/health` | `UP`/`DOWN` overall and per component (db, redis, rabbit, ...), no details | Open |
| `/actuator/health/liveness` | Is the process alive; no dependencies | Open |
| `/actuator/health/readiness` | Should it get traffic; no dependencies either | Open |
| `/actuator/info` | Build group, artifact and version | Open |
| `/actuator/prometheus` | Metrics, for Prometheus to scrape | Open |

To call them from the host, go through a container on the network:
`docker compose exec prometheus wget -qO- http://app:9000/actuator/health`.
[observability.md](observability.md) explains what each one is for.

## Errors

Every error, whoever produced it, is RFC 9457 `application/problem+json`:

| Field | Meaning |
|---|---|
| `type` | Always `about:blank` for now: the status says it all. Spring leaves it out of some bodies, which per the RFC means the same |
| `title` | The HTTP reason phrase |
| `status` | The HTTP status, repeated |
| `detail` | What went wrong, for a human. Never an exception message from the server |
| `instance` | The request path, so a bug report says which endpoint |

Parse on `status`, show `detail` if anything. The real responses:

`401`, no session and no token. The `WWW-Authenticate` header is the RFC
6750 one, pointing at the metadata document:

```
HTTP/1.1 401 Unauthorized
Content-Type: application/problem+json;charset=ISO-8859-1
Www-Authenticate: Bearer resource_metadata="http://localhost/.well-known/oauth-protected-resource"

{"type":"about:blank","title":"Unauthorized","status":401,"detail":"A valid bearer token or a login session is required.","instance":"/api/v1/me"}
```

`401`, invalid token. Same body; the header says why:

```
Www-Authenticate: Bearer error="invalid_token", error_description="An error occurred while attempting to decode the Jwt: Malformed token", error_uri="https://tools.ietf.org/html/rfc6750#section-3.1", resource_metadata="http://localhost/.well-known/oauth-protected-resource"
```

`403`, a cookie request writing without the CSRF header:

```
HTTP/1.1 403 Forbidden
Content-Type: application/problem+json;charset=ISO-8859-1

{"type":"about:blank","title":"Forbidden","status":403,"detail":"Access to this resource is denied.","instance":"/logout"}
```

`400`, an invalid request body. `errors` names each field, in the same
notation as the request (`events[0].number`):

```
HTTP/1.1 400 Bad Request
Content-Type: application/problem+json

{"detail":"The request has invalid fields.","instance":"/api/v1/tracking/events","status":400,"title":"Bad Request","errors":[{"field":"events[0].number","message":"not a valid tracking number: check digit does not match the serial"},{"field":"events[0].facility","message":"unknown facility"}]}
```

Malformed JSON says `"The request body could not be read."`, with an
`errors` entry when the bad value has a place, such as an unknown event
type.

`404`, a route that doesn't exist, or a lookup that found nothing: the
same body either way. Outside the public paths an unauthenticated request
gets `401` first, before any routing:

```
HTTP/1.1 404 Not Found
Content-Type: application/problem+json

{"detail":"Nothing was found at this address.","instance":"/api/v1/nope","status":404,"title":"Not Found"}
```

`405`, the wrong method, with `Allow`:

```
HTTP/1.1 405 Method Not Allowed
Allow: GET
Content-Type: application/problem+json

{"detail":"Method 'POST' is not supported.","instance":"/api/v1/me","status":405,"title":"Method Not Allowed"}
```

`429`, see "Rate limit" below:

```
HTTP/1.1 429 Too Many Requests
Retry-After: 10
Content-Type: application/problem+json;charset=ISO-8859-1

{"type":"about:blank","title":"Too Many Requests","status":429,"detail":"Rate limit exceeded.","instance":"/api/v1/me"}
```

`500`, a bug. The exception is logged on the server with the trace id;
the caller only gets `"detail":"Something went wrong processing this
request."`.

## Rate limit

- Counted in Redis, so a limit holds across app instances. Two stages:
  - Before authentication, per source IP: a flood guard (dev: 200 per
    10 s) that covers failed and garbage-token requests too. `/docs` has
    its own bucket (100 per 10 s), since one page load is about 11
    requests.
  - After authentication, by caller: anonymous per IP, a signed-in
    person per subject, an integrator (client-credentials token) per
    client. Dev allows 20 per 10 s for each. A request counts against
    both stages.
- The numbers are arbitrary until a load test sets real ones.
- Past a limit: `429` with `Retry-After`, the seconds left in the
  window.
- Exempt: actuator on port 9000, and back-channel logout (every call comes
  from Keycloak's one address).
- If Redis is down, the limit fails open: requests go through, and
  `ratelimit_redis_errors_total` counts the skipped checks. Each request
  then waits up to the 500 ms Redis timeout.
- Locally on Docker Desktop every request from the host arrives from the
  same gateway address, so the browser, curl and test scripts share one
  budget. Clicking around fast while a script runs can hit it.

## Known gaps

Tracked in the roadmap backlog. Clients should not depend on any of
these:

- The bodies written by filters (`401`, `403`, `429`) declare
  `charset=ISO-8859-1` instead of UTF-8 (audit C1). Today's texts are
  ASCII, so nothing breaks yet.
- `Retry-After` is always the full window, not the time left in it
  (audit C2).
- An exception that escapes the filter chain, such as the app failing to
  reach Keycloak's signing keys, comes back as Boot's default error JSON,
  not problem+json.
- `/api/v1/me` echoes every claim.
