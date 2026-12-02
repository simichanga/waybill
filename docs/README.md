# Developer docs

How Waybill works, written for the people building it. A new
developer should be able to go from a fresh clone to changing any part of
the system with these pages: how the pieces fit, how a request moves
through them, the API, login, the frontend, and why each choice was made.

The same files are also a website with search and drawn diagrams. With
the stack running, open `http://localhost:8083/`, or the Docs entry on the
dev tools page at `http://localhost:8000/`. See "The docs site" below.

## Your first day

1. Read [How it works](how-it-works.md) if you come from WAR files on
   Tomcat, then the [System overview](overview.md).
2. Get the stack running with the quick start in the root
   [README](../README.md).
3. Sign in at `http://localhost/` with the test user (the dev tools page
   has the login). Then find your own request in the logs, in Zipkin and in
   Grafana; [Observability](observability.md) shows how.
4. Get a token and call the API by hand, as in the
   [API reference](api.md).
5. Run the backend tests, see [Testing and CI](testing.md).
6. Skim [Architecture decisions](architecture.md). Each section says what
   was chosen and why; come back to it whenever something looks odd.

## Start here

- [How it works](how-it-works.md) - a short tour for someone who knows
  Java 8 and Tomcat and nothing about distributed systems.
- [System overview](overview.md) - the pieces, one request start to
  finish, the ideas worth knowing, and the Romanian terms.
- [Running the project](../README.md) - the root README: quick start,
  frontend dev server, Keycloak theme and realm, tests, CI locally.
- [Local development](local-development.md) - working on the running
  stack day to day, and what to do when it misbehaves.

## Guides

- [Backend](backend.md) - the code package by package, the request
  pipeline, configuration, and adding an endpoint.
- [API reference](api.md) - every route the stack serves today, how to
  authenticate, the error format and the rate limit.
- [Login and sessions](authentication.md) - Keycloak, the browser login
  (BFF), token refresh, logout, and machine clients.
- [Frontend](frontend.md) - the React SPA, its contract with the backend,
  and the Keycloak login theme.
- [Infrastructure](infrastructure.md) - the containers, their ports, the
  edge proxy's routes, configuration and images.
- [Deployment](deployment.md) - staging and production: the compose file,
  the env file, bringing an environment up, TLS.
- [Observability](observability.md) - logs, metrics and traces, and
  following one request through all three.
- [Testing and CI](testing.md) - what the tests cover, the quality gates,
  and the CI workflow.

## Decisions and plans

- [Architecture decisions](architecture.md) - decisions made so far and
  why. Update this when a decision is made or changed.
- [Roadmap](roadmap.md) - what's done, what's next, roughly in order.
  Update this when an increment finishes.
- [Capacity estimates](capacity-estimates.md) - theoretical sizes,
  latency, throughput and failure order for Track and Trace at the volume
  targets, and the load tests that would confirm them. Estimates only.
- [Disaster recovery](disaster-recovery.md) - what is backed up, what may
  be lost, and how we get back. A plan, nothing automated yet.
- [Audit, 2026-11-10](audit-2026-11-10.md) - findings from a full read of
  the repo and the running stack on that date. Open items are tracked in
  the roadmap backlog.

## Built, or only decided

The project is early. Login, the request pipeline and the tooling around
them are built; the business itself (Track and Trace first) is designed
but not written yet. Several pages describe both, so the guides say which
is which. When a guide says "not built yet", the decision is recorded in
[architecture.md](architecture.md) and the work is on the
[roadmap](roadmap.md).

## The docs site

`docs/site/` turns the root README and every page in `docs/` into a static
site with [VitePress](https://vitepress.dev/). The compose service `docs`
builds it and serves it on `127.0.0.1:8083`. The site reads the Markdown
where it is; nothing is copied, and no page exists only in the site.

Writing a page:

- Plain Markdown that reads well on GitHub and in an IDE too. No
  VitePress-only syntax (frontmatter, `:::` containers, Vue components).
- Link other pages with relative links (`[API](api.md)`). The build fails
  on a link to a page that doesn't exist, and CI runs the build.
- Diagrams are `` ```mermaid `` fences. GitHub draws them, and so does
  the site.
- ASCII only. Plain, direct sentences that say what something is and
  why; no marketing tone, no filler.
- To add a page to the sidebar, add a `- [Title](page.md) - ...` line under
  one of the headings above. The sidebar is built from this file, so there
  is no second list to update.

Previewing while you write, with live reload:

```
cd docs/site
npm ci
npm run dev
```

Then open `http://127.0.0.1:5174/docs/README`. After a change, `docker
compose up -d --build docs` updates the copy on port 8083.
