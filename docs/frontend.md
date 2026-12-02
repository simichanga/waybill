# Frontend

Two small React packages, both React 19, Vite 8 and TypeScript, linted
with oxlint:

| Package | What | Ships in |
|---|---|---|
| `frontend/` | The SPA: everything at `http://localhost/` that isn't Keycloak | The `web` container |
| `keycloak/theme/` | The sign in, register and other Keycloak pages, in the SPA's look | The Keycloak image |

The decisions behind both are in [architecture.md](architecture.md),
"Frontend" and "User accounts".

## The SPA today

It has two screens, signed out and signed in, and exists to prove the
login end to end. The real screens start with Track and Trace.

```
frontend/
  index.html               the page shell, lang="ro"
  src/
    main.tsx               mounts <App/>, loads the Inter font and index.css
    App.tsx                the screens: loading, signed out, signed in, error
    api.ts                 every call to the backend
    i18n.ts                the Romanian and English strings
    index.css              design tokens and all styles
    assets/                the Waybill mark
  public/favicon.svg
  Caddyfile                how the web container serves the build
  Dockerfile               Node build stage, then Caddy with dist/
  vite.config.ts
```

`App` is a small state machine. On load it calls `GET /api/v1/me` and
lands in one of four states:

| Answer | State | Shows |
|---|---|---|
| 200 | `signedIn` | The account card from the claims |
| 401 | `signedOut` | The sign in button |
| 429 | `error` (rate limited) | "Too many requests", with a retry button |
| anything else, or no answer | `error` | "Service not responding", with a retry button |

## The contract with the backend

All of it is in `src/api.ts`, and it is short on purpose:

- **Same origin.** The SPA calls `/api/...` relative to the page. The
  edge proxy sends it to the app. No base URL, no CORS.
- **No tokens.** The session cookie rides along on every call
  automatically; JavaScript can't read it and never needs to.
- **Signed in or not is one call.** `GET /api/v1/me` answers `200` or
  `401`. The API never redirects a browser to a login page, so the SPA
  doesn't have to tell a login page apart from data.
- **Sign in is a navigation**, not a fetch: a plain link to
  `/oauth2/authorization/keycloak?lang=ro` (or `en`). The login is a chain
  of redirects through Keycloak, and it comes back to `/`. A failed login
  comes back to `/?login_error`.
- **Sign out is a fetch**: `POST /logout` with the header `X-XSRF-TOKEN`
  set to the `XSRF-TOKEN` cookie. The redirects through Keycloak's logout
  stay on the one origin, so fetch follows them, then the page reloads `/`.
- **Every write sends `X-XSRF-TOKEN`.** Without it the backend answers
  `403`. Today `/logout` is the only write; new ones follow the same
  pattern.
- **Errors are problem+json.** Branch on `status`. [api.md](api.md) has
  every shape.

How the login works on the server side is in
[authentication.md](authentication.md).

## How it is served

The `web` container is Caddy with the built `dist/` folder
(`frontend/Caddyfile`). The edge proxy sends it every path that isn't the
API, the login endpoints or Keycloak.

- **Caching.** `/assets/*` have content hashes in their names and are
  cached for a year. `index.html` and everything else is `no-cache`, so a
  deploy shows up on the next load. A missing asset is a `404`, never
  `index.html`, which would then be cached for a year.
- **Client-side routes.** An unknown path gets `index.html`, ready for a
  router.
- **Headers.** `nosniff`, `X-Frame-Options: DENY`, no referrer, and a CSP
  of `default-src 'self'` (plus `object-src 'none'`, `frame-ancestors
  'none'` and friends).

### Rules the CSP sets for you

- No third-party hosts: no CDN scripts, no Google Fonts, no analytics
  snippets. Fonts are self-hosted from `@fontsource-variable/inter`.
- No inline `<script>` and no `<style>` blocks in the HTML.
- No `data:` URIs. Vite inlines small assets as `data:` by default; that
  is turned off (`build.assetsInlineLimit: 0`) because the CSP blocks
  them. When this bites, the build and curl look fine and only a real
  browser's console shows the violation, so check there.

## Working on it

Run Vite on the host and point the edge at it, so the browser stays on
`http://localhost/` and the login redirects and cookies work as in
compose. The commands are in the root README, "Frontend dev server". In
short: `npm run dev` in `frontend/`, then
`WEB_UPSTREAM=host.docker.internal:5173 docker compose up -d caddy`.

- Don't open `:5173` directly. Keycloak only redirects back to
  `PUBLIC_URL`, so login fails there.
- Vite listens on `127.0.0.1:5173` (`vite.config.ts`), not `localhost`,
  which on Windows can end up IPv6-only where Docker can't reach it. Hot
  reload goes through the proxy on port 80.
- `docker compose up -d caddy` without the variable switches back to the
  built `web` container.

`npm run lint` and `npm run build` (type-check, then bundle) are what CI
runs, together with `npm audit --omit=dev`.

## Language

Romanian is the default and English the alternative, remembered in
`localStorage` under `awb.lang`. The strings are a plain dictionary in
`src/i18n.ts`, one object per language with the same keys (TypeScript
enforces that). Romanian uses the formal "dumneavoastra" form, and the
SPA and the Keycloak pages share the same wording.

The language travels into the login: the sign in link carries `?lang=`,
and Keycloak's pages open in it. Switching language on Keycloak's page
doesn't change the SPA's remembered choice.

A plain dictionary is fine for two screens. Lingui replaces it when the
real screens arrive (below).

## Look

- A deep teal, `#0f6b5a`, for the signed-out brand panel, the signed-in
  top bar and the buttons; text is ink and grey. The tokens are custom
  properties at the top of `src/index.css`.
- The logo is a small SVG mark (`assets/waybill-mark.svg`, a route drawn
  as a W on a white tile) with the name next to it as text, so the name
  renders in Inter like the rest of the page.
- The font is Inter.
- Plain CSS for now. CSS Modules over the same custom properties come with
  the real screens.

## Keycloak theme

Keycloak serves the sign in, register, verify email and reset password
pages itself; that is what makes MFA, email verification and password
reset work without our code. `keycloak/theme` makes them look like the
SPA. It is built with [Keycloakify](https://www.keycloakify.dev/), which
lets the theme be written in React.

```
keycloak/theme/
  src/login/
    KcPage.tsx             picks the page: ours for sign in and register, stock for the rest
    Template.tsx           the shared layout: brand panel, language switch, footer
    pages/Login.tsx        sign in, our own markup
    pages/Register.tsx     register, our own markup (fixed fields)
    i18n.ts                strings, and overrides of Keycloak's own messages
    messages_ro.ts         Keycloak's Romanian, generated (below)
  src/email/               the verification and reset email texts, plain Keycloak properties
  scripts/messages-ro.mjs  regenerates messages_ro.ts after a Keycloak upgrade
  vite.config.ts           theme name "awb", login pages only
```

- Every page other than sign in and register is Keycloakify's stock markup
  inside our `Template`, styled through a class map, without Keycloak's
  own CSS.
- Register has fixed fields (first name, last name, email, password,
  confirm). A new profile attribute means editing `Register.tsx`.
- Keycloakify reads `i18n.ts` statically at build time. Keep its shape
  (a bare `() => import('./messages_ro')`, plain literals), or Romanian
  silently drops out of the built theme.
- The pages keep Keycloak's element ids (`#username`, `#password`,
  `#kc-login`), which browser tests rely on.

Working on it: `npm run lint` and `npm run build` in `keycloak/theme` are
the fast checks. The jar itself needs Maven, which the Docker build has,
so the real check is `docker compose up -d --build keycloak` and a look in
the browser. Accounts survive the rebuild. CI builds the jar too.

The theme copies the mark and repeats the tokens and some strings from
the SPA, kept in step by hand. That is the price of it shipping with
Keycloak rather than with the SPA.

## Decided, not built yet

The stack for the screens that follow is decided, and each piece arrives
with the first screen that needs it (architecture.md, "Frontend"):

| Concern | Choice |
|---|---|
| Routing | TanStack Router, typed routes and search params |
| Server state | TanStack Query; no global store |
| API client | Types generated from the backend's OpenAPI document (openapi-typescript, openapi-fetch), regenerated in CI |
| Forms | React Hook Form with Zod |
| i18n | Lingui, compiled messages, ICU plurals |
| Styling | CSS Modules; Radix or React Aria for accessible primitives |
| Tests | Vitest, Testing Library, MSW; Playwright end to end in CI; axe on each screen |
| Formatting | Prettier |
| Speed | Per-route code splitting, a bundle size budget in CI |
