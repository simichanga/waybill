# Login and sessions

Who the user is, how they sign in and out, and how a machine client proves
who it is. The decisions and the reasons behind them are in
[architecture.md](architecture.md), "Security" and "User accounts"; this
page shows how it works when it runs.

## The pieces

- **Keycloak** owns user accounts: passwords, email verification, password
  reset, the sign in and register pages. Our Postgres has no users table
  and our code never sees a password.
- **The app** trusts tokens from one Keycloak realm, `awb-dev`, and runs
  the browser login on the user's behalf (the BFF pattern).
- **Redis** holds the browser sessions, with the tokens inside them.
- **The SPA** never handles a token. It has a cookie it can't read, and
  that is all.

### The realm

`keycloak/realm-awb-dev.json` is imported when Keycloak first starts with
an empty database. Afterwards Keycloak keeps its state in its own
Postgres database, so accounts survive restarts, and edits to the file
only take effect after a realm reset (root README, "Keycloak realm").

| Client | Used by | Can do |
|---|---|---|
| `awb-web` | The app, for browser logins | Authorization code flow with PKCE (S256) only. Confidential, secret in `.env`. Redirects only to `$PUBLIC_URL/...`. Access tokens live 10 minutes. Back-channel logout to `http://app:8080/logout/connect/back-channel/keycloak` |
| `awb-backend` | Machine clients, tests, curl | Client credentials, and the password grant for tests only. An audience mapper puts `awb-backend` in `aud` |
| `awb-integrator-dev` | Integrator stand-in, tests, curl | Client credentials only, with the `tracking:write` scope (the only client that has it) and the `awb-backend` audience. Sends scans |
| `other-client` | Tests only | Gets tokens without our audience, so a test can prove they are rejected |

The realm file lists every client scope, Keycloak's defaults included:
a realm file that declares any client scope gets only those, and
without `profile`, `roles` or `basic` the tokens lose their claims. A new
scope goes next to the others, never in a list of its own.

One seeded user exists, `test-user@example.com`, with the password in the
realm file. Everyone else registers.

### The production realm

Staging and production run realm `awb` from `keycloak/realm-awb.json`,
which keycloak-config-cli applies on every deploy. It is the dev realm
without the test user, `other-client` and `awb-integrator-dev`, and its
`awb-backend` has no secret and no grants: it exists only as the
audience. The `awb-web` secret, the public URL and the mail server come
from the environment (`KEYCLOAK_WEB_CLIENT_SECRET`, `PUBLIC_URL`,
`APP_INTERNAL_URL`, `SMTP_*`). Integrator clients are created by hand in
the admin console, like `awb-integrator-dev`: client credentials only,
the `tracking:write` scope and the `awb-backend` audience mapper. A
deploy leaves them alone. Why it is applied this way: architecture.md,
"Production realm".

### Two URLs for one Keycloak

The browser reaches Keycloak through the edge, at `$PUBLIC_URL/auth`. The
app can't: inside its container, `localhost` is the app itself. So the app
talks to Keycloak on the compose network, at `http://keycloak:8080/auth`.

| Used for | URL | Comes from |
|---|---|---|
| Sending the browser to log in and out, and the `iss` check | `$PUBLIC_URL/auth/realms/awb-dev` | `KEYCLOAK_ISSUER_URI` |
| Fetching signing keys, swapping codes for tokens, refreshing | `http://keycloak:8080/auth/realms/awb-dev` | `KEYCLOAK_INTERNAL_URI` |

Keycloak writes `iss` from its configured public hostname (`KC_HOSTNAME`),
never from the address a request came in on. That is why the stack answers
to one name, `PUBLIC_URL`, and why opening it under another name breaks
the login (see [local-development.md](local-development.md),
"Troubleshooting").

Because the app can't reach the public URL, it skips OpenID discovery and
is told each endpoint directly. `LoginClientConfig` puts back what
discovery would have given: the issuer for the ID token check, the
end-session endpoint for logout, and PKCE.

## Browser login

The SPA's sign in button is a plain link to
`/oauth2/authorization/keycloak?lang=ro`. Everything after that is
redirects:

```mermaid
sequenceDiagram
    participant B as Browser
    participant A as app
    participant R as Redis
    participant K as Keycloak
    B->>A: GET /oauth2/authorization/keycloak?lang=ro
    A->>R: new session holding state, nonce, PKCE verifier
    A-->>B: 302 to Keycloak, SESSION and XSRF-TOKEN cookies
    B->>K: GET /auth/realms/awb-dev/protocol/openid-connect/auth?...&ui_locales=ro
    K-->>B: the themed sign in page
    B->>K: email and password
    K-->>B: 302 to /login/oauth2/code/keycloak?code=...&state=...
    B->>A: GET /login/oauth2/code/keycloak?code=...&state=...
    A->>K: POST token endpoint on keycloak:8080 with code, verifier, client secret
    K-->>A: ID token, access token, refresh token
    A->>A: check the ID token: signature, iss, aud, nonce
    A->>R: user and tokens into the session, sid into the logout registry
    A-->>B: 302 to /
    B->>A: GET /api/v1/me with the cookie
    A-->>B: 200 and the user's claims
```

What each step guards against:

- **state** ties the callback to the browser that started the login, so
  an attacker can't complete a login into someone else's browser.
- **PKCE** (`code_challenge` out, the verifier on the token call) makes a
  stolen code useless without the verifier, which never leaves the app.
- **nonce** ties the ID token to this login, so an old token can't be
  replayed.
- **The client secret** proves to Keycloak that the code is being swapped
  by our app.
- **ui_locales** is a convenience: `UiLocalesAuthorizationRequestResolver`
  turns `?lang=ro|en` into it, so Keycloak's pages open in the language
  picked in the SPA.

A failed login (wrong state, a refused code) lands on `/?login_error`,
and the SPA shows a message. A wrong password never reaches the app;
Keycloak shows it on its own page.

### What the browser holds

| Cookie | Readable by JavaScript | What |
|---|---|---|
| `SESSION` | No (`HttpOnly`, `SameSite=Lax`, `Path=/`; `Secure` once there is TLS) | The Spring Session id. Everything else is in Redis |
| `XSRF-TOKEN` | Yes, on purpose | The CSRF token the SPA echoes as `X-XSRF-TOKEN` on writes |

Keycloak sets its own cookies under `/auth/realms/awb-dev/`, for its SSO
session. The app never reads them.

### What Redis holds

| Key | What | Expires |
|---|---|---|
| `spring:session:sessions:<id>` | One browser session: the signed-in user (from the ID token) and the access, refresh and ID tokens | 30 minutes after the last request |
| `oidc-session:<sid>` | Keycloak's session id mapped to our session ids, for back-channel logout | After Keycloak's SSO Session Max (10h) |
| `ratelimit:<bucket>:<key>` | Rate limit counters (key: IP, subject or client id), not login related | After the rate limit window |

You can look at them read-only in Redis Commander, linked from the dev
tools page.

## Every browser request after that

```mermaid
flowchart TD
    Req["Request with SESSION cookie"] --> Load["Load the session from Redis"]
    Load --> Has{"Session found?"}
    Has -->|"no"| U401["401, the SPA shows sign in"]
    Has -->|"yes"| Exp{"Access token expires<br/>within a minute?"}
    Exp -->|"no"| Go["Continue to the controller"]
    Exp -->|"yes"| Refresh["Refresh with Keycloak"]
    Refresh -->|"new tokens"| Save["Save them in the session"] --> Go
    Refresh -->|"invalid_grant:<br/>Keycloak's session is gone"| End["End our session"] --> U401
    Refresh -->|"timeout, 5xx:<br/>Keycloak unreachable"| Grace{"Within 30 minutes of<br/>the token's expiry?"}
    Grace -->|"yes"| Go
    Grace -->|"no"| End
```

The user is identified by the ID token kept in the session; the access
token is never sent anywhere by the app today. `TokenRefreshFilter` still
refreshes it, because a refresh is what keeps Keycloak's SSO session alive
while ours is in use, and a refused refresh is how we learn that Keycloak
ended it.

Only `invalid_grant` ends the session. Anything else means Keycloak is
unreachable, not that the user was revoked, so the session carries on
for a grace period, the failure is counted in `auth_refresh_errors_total`,
and that app instance waits 10 seconds before asking Keycloak again. The
reasons, and how the timeouts on both sides fit together, are in
architecture.md ("User accounts", the timeouts table).

## Logout

The SPA posts to `/logout` with `fetch`, carrying `X-XSRF-TOKEN`:

```mermaid
sequenceDiagram
    participant B as Browser
    participant A as app
    participant K as Keycloak
    B->>A: POST /logout with X-XSRF-TOKEN
    A->>A: invalidate the session
    A-->>B: 302 to Keycloak's logout, with id_token_hint
    B->>K: GET .../protocol/openid-connect/logout
    K->>K: end the SSO session, clear its cookies
    K-->>B: 302 to /
    B->>A: GET /api/v1/me
    A-->>B: 401, signed out
```

Ending Keycloak's session too is the point: otherwise the next sign in
would go straight through without a password.

### Back-channel logout

When a session ends on Keycloak's side (an admin signs a user out or
disables them), Keycloak tells the app directly, server to server:

```mermaid
sequenceDiagram
    participant K as Keycloak
    participant A as any app instance
    participant R as Redis
    K->>A: POST /logout/connect/back-channel/keycloak, signed logout token
    A->>A: validate the token: signature, iss, aud, events
    A->>R: look up oidc-session:<sid>
    A->>R: delete those Spring sessions
    A-->>K: 200
```

The registry lives in Redis rather than in memory (Spring's default), so
whichever instance Keycloak calls finds sessions created on any other.
The call goes to `app:8080` on the compose network; the edge doesn't route
it.

## Machine clients

Systems with no browser, such as an integrator, a script or a test, use a
bearer token:

1. Get an access token from Keycloak's token endpoint, usually with the
   client credentials grant ([api.md](api.md) has the curl).
2. Send it on every request as `Authorization: Bearer <token>`.

The app checks the token's signature against Keycloak's public keys
(fetched from the internal URL and cached), that `iss` is the
realm's public URL, that `aud` contains `awb-backend`, and that it hasn't
expired. No call to Keycloak and no database lookup per request. No
session is created, and an invalid token gets `401` with a
`WWW-Authenticate` header saying why.

The audience check is what stops a token Keycloak issued for some other
client in the same realm from working here. The test suite proves it with
`other-client`.

## Accounts

- **Sign up**: the "create an account" link on Keycloak's sign in page
  opens the register form (first name, last name, email, password). Email
  is the username.
- **Email**: Keycloak sends a verification link, and the account can't
  sign in until it is clicked. Password reset works the same way. In dev,
  every email lands in Mailpit (`http://localhost:8025`); nothing leaves
  the machine.
- **Admin**: Keycloak's admin console is at `http://localhost:8180/auth`,
  loopback only, with the admin login from `.env`. It is not on the public
  origin.
- **Language**: Romanian by default, English on request, on both the SPA
  and Keycloak's pages and emails.

The pages themselves are a React theme inside the Keycloak image, see
[frontend.md](frontend.md), "Keycloak theme".

## Where it is in the code

| Concern | File |
|---|---|
| Chains, CSRF, logout, back-channel wiring | `backend/.../security/SecurityConfig.java` |
| Login client: issuer, end-session, PKCE, tokens in the session, refresh timeouts | `backend/.../security/LoginClientConfig.java` |
| Token refresh and its failure handling | `backend/.../security/TokenRefreshFilter.java` |
| Back-channel logout registry | `backend/.../security/RedisOidcSessionRegistry.java` |
| `?lang=` to `ui_locales` | `backend/.../security/UiLocalesAuthorizationRequestResolver.java` |
| Login properties | `application.yml`, `spring.security.oauth2.*` and `app.login.*` |
| Realm, clients, timeouts, test user | `keycloak/realm-awb-dev.json` |
| The SPA's side | `frontend/src/api.ts` |

The integration tests (`WaybillApplicationTests`) drive every flow
above against a real Keycloak: login and logout, back-channel logout, a
forged logout token, refresh, and a refresh Keycloak refuses.

## Realm hardening

Realm settings in the realm file (audit S4), so a production realm
derived from it starts with them:

- Brute-force detection: 5 failed logins in a row lock the account for a
  minute, longer with each further lockout up to 15 minutes. The count
  resets after 12 hours without a failure. It is per account, the
  seeded test user included. An admin unlocks one in the admin console
  (Users, the user, Unlock) or with `DELETE
  /auth/admin/realms/awb-dev/attack-detection/brute-force/users/<id>`.
- Password policy: at least 12 characters, not the username or the email.
  Checked when a password is set; existing passwords keep working. The
  register page shows the reason on the password field.
- Login events (logins, failures, registrations, lockouts) and admin
  events, kept 30 days in Keycloak's database, under Events in the admin
  console. Admin events leave out the changed representation, which can
  carry client secrets.
- `sslRequired` stays at Keycloak's `external` until there is TLS.

## Not built yet

- **Roles.** Any signed-in user or valid token reaches every endpoint
  except sending scans, which needs the `tracking:write` scope. Customer
  and staff come with the first endpoint that needs them; the staff
  organization tree after that (architecture.md, "Authorization").
- **MFA**, once there is a policy for who needs it.
- **Company accounts** (a master account inviting its children) and staff
  invites, through Keycloak Organizations.
- **Google sign-in**, deferred; the plan is in architecture.md.
