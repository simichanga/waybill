# Local development

Working on the running stack day to day, and what to do when it
misbehaves. Getting it running the first time is the quick start in the
root [README](../README.md); what each container is and who can reach it
is in [infrastructure.md](infrastructure.md).

## The addresses you will use

| Address | What |
|---|---|
| `http://localhost/` | The app, through the edge proxy. Use exactly the `PUBLIC_URL` name, see below |
| `http://localhost:8000/` | The dev tools page: every tool, its dev login, whether it answers |
| `http://localhost:8083/` | These docs |
| `http://localhost:8180/auth` | Keycloak's admin console |
| `http://localhost:8025/` | Mailpit, where every email Keycloak sends lands |

The test user is `test-user@example.com` / `test-user-dev-password`; the
dev tools page has the other logins with a click to copy.

## Everyday commands

From the repo root:

| To | Run |
|---|---|
| See what's running and healthy | `docker compose ps` |
| Rebuild and restart one service after a change | `docker compose up -d --build app` (or `web`, `keycloak`, `docs`) |
| Pick up an edited Caddyfile | `docker compose restart caddy` (or `devtools`) |
| Follow the app's logs | `docker compose logs -f app` |
| Check the app's health | `docker compose exec prometheus wget -qO- http://app:9000/actuator/health` |
| Stop everything, keep the data | `docker compose down` |
| Stop and delete all data | `docker compose down -v`. This deletes every registered account too |

Run a build in the foreground and one at a time; see "Docker stops
answering" below.

## Working on each part

| Part | Loop | More |
|---|---|---|
| Backend | Edit, `./mvnw clean verify` in `backend/`, then `docker compose up -d --build app` to try it in the stack. No hot reload in compose | [backend.md](backend.md), [testing.md](testing.md) |
| SPA | Vite dev server behind the edge, hot reload | [frontend.md](frontend.md), root README "Frontend dev server" |
| Keycloak theme | `npm run build` in `keycloak/theme/` for a quick check, then `docker compose up -d --build keycloak` | [frontend.md](frontend.md), "Keycloak theme" |
| Realm (`keycloak/realm-awb-dev.json`) | Edit, then reset the realm: it is only imported into an empty database | Root README, "Keycloak realm" |
| Edge routes | Edit `caddy/Caddyfile`, `docker compose restart caddy` | [infrastructure.md](infrastructure.md) |
| Dashboards | Edit in Grafana, export the JSON over `grafana/dashboards/awb-backend.json` | [observability.md](observability.md) |
| Docs | `npm run dev` in `docs/site/`, open `http://127.0.0.1:5174/docs/README` | [README.md](README.md), "The docs site" |

## Using the stack from another device

The stack answers to one name, `PUBLIC_URL` in `.env` (default
`http://localhost`). To open it from a laptop on the same LAN or tailnet:

1. Set `PUBLIC_URL` to the address the laptop will use, for example
   `http://my-pc.example.ts.net`. Use the name the browser will type: a
   MagicDNS name and its 100.x address are different origins.
2. Reset the Keycloak realm so the new redirect URIs are imported (root
   README, "Keycloak realm"). This deletes registered accounts.
3. `docker compose up -d`, and use that address on this machine too.

Only port 80 is open to the network. For a loopback tool such as the dev
tools page, the docs or Grafana, forward its port, for example
`tailscale serve --bg --http=8000 http://127.0.0.1:8000`, and turn it off
afterwards with `tailscale serve --http=8000 off`. The dev tools page
shows the dev logins to anyone who can open it.

## Troubleshooting

### Sign in fails with "Invalid parameter: redirect_uri"

You opened the app under a name other than `PUBLIC_URL`: `127.0.0.1`
instead of `localhost`, an IP address, or `localhost` while `PUBLIC_URL`
is a Tailscale name. The app builds the redirect URI from the address you
came in on, and Keycloak only accepts the one in the realm. Open the app
under the `PUBLIC_URL` name. Keycloak's log shows the rejected value:

```
docker compose logs keycloak | grep invalid_redirect_uri
```

### A service won't start or can't log in after a git pull

Most likely `.env` is missing a variable that `.env.example` gained.
Compose substitutes an empty string for a missing variable and carries
on, so the symptom is a service that exits or fails to log in (Postgres
refusing an empty password, the app failing to authenticate to Redis),
while the others look healthy. Compare the two files and copy the new
lines over.

### Docker stops answering

`docker compose up --build` or `docker compose ps` hangs with no output,
and `docker version` times out without a server version. The Docker
Desktop engine has hung; nothing in the repo is wrong. Restart Docker
Desktop from the tray. If that hangs too, quit it, run `wsl --shutdown`,
and start it again.

It has happened while two compose builds of this project ran at once.
Run builds in the foreground and one at a time.

### `up` stops with "dependency failed to start"

On a first start, Keycloak creates its schema and imports the realm,
which can take a couple of minutes on a slow machine. If its healthcheck
gives up, the services that depend on it stay unstarted. Run `docker
compose up -d` again; it continues from where it stopped.

### Lots of `429 Too Many Requests` in dev

The dev limit is 20 requests per 10 seconds per source address, and on
Docker Desktop every request from the host arrives from the same gateway
address. The browser, curl and test scripts share one budget. Wait ten
seconds. If you run browser test scripts back to back, leave a pause
between them; a page that suddenly says "service not responding" may be
this. `docker compose logs app | grep '"status":429'` confirms it.

### A tool shows as down on the dev tools page

Green there means the dev tools container reached the service, not that
it's healthy; red means it couldn't. Zipkin is the usual one: it runs out
of memory after about a day. `docker compose up -d zipkin`.

### A port is taken, or a tool answers that isn't ours

Docker Desktop on Windows can lose a port to another local process
without an error, so requests reach the other process. That is why
Grafana is on 3001. Check what holds a port with
`Get-NetTCPConnection -LocalPort <port>` (PowerShell) or `netstat -ano`.

### Vite dev server: connection refused through the proxy

Vite must listen on `127.0.0.1`, which `frontend/vite.config.ts` sets;
`localhost` can end up IPv6-only on Windows, where Docker's
`host.docker.internal` can't reach it. If you call Vite directly with the
`host.docker.internal` host name you get a `403` from its host check;
through the proxy it works.

### `npm ci` fails with EPERM on Windows

A leftover Node process (an old dev server) still holds a file in
`node_modules`. Find it with
`Get-CimInstance Win32_Process -Filter "Name='node.exe'"` and stop it.

### The formatting check fails

`./mvnw spring-javaformat:apply` in `backend/`, then commit the result.

### Files show as changed with no visible difference

Line endings. `.gitattributes` forces LF (CRLF only for `*.cmd`), but a
checkout from before it, with `core.autocrlf=true`, can leave CRLF files
around. `git add --renormalize .` fixes the index.
