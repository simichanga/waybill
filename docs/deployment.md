# Deployment

How staging and production run, and how to bring one up. The decisions
behind it are in [architecture.md](architecture.md), "Deployment".

## What runs

`deploy/compose.yml` is the whole environment: the app, the SPA, Keycloak,
Postgres, both Redis instances, RabbitMQ and the Caddy edge. Staging and
production use the same file. What differs is the env file and the
compose project name.

Compared with the dev stack in `docker-compose.yml`:

- Images come from the registry by tag (`AWB_VERSION`: a commit SHA from
  master, or a release version). Nothing is built on the host.
- The app runs the `prod` profile with a 2 GB limit (1.5 GB heap, G1). No
  dev seed.
- Keycloak runs `start --optimized` with realm `awb`. On every `up`,
  `keycloak-config` (keycloak-config-cli) applies `keycloak/realm-awb.json`
  and exits; the app only starts once it succeeded, so a realm that fails
  to apply stops the deploy before the new app takes over.
- Keycloak has its own database user. Its database is created on the
  first start of an empty Postgres volume (`deploy/postgres/init`).
- Postgres is `postgres:18-alpine` with WAL-G added (`postgres/Dockerfile`),
  and archives every WAL segment (Backups, below). Its image is tagged by
  the git tree of `postgres/`, which `deploy.sh` writes into the env file
  as `AWB_POSTGRES_VERSION`, so a deploy restarts the database only when
  that image changed.
- No Mailpit, Zipkin, Prometheus, Grafana, tool UIs or dev tools page.
  Trace export is off until production observability is decided
  (roadmap backlog).
- Only the edge is published to the network. The Keycloak admin console
  and the RabbitMQ UI are on loopback ports, for an SSH tunnel.

## The env file

`deploy/env.example` lists every variable with a comment. Copy it to a
file outside the repo, readable only by whoever deploys, and fill in
every `change-me`. Compose refuses to start while one is missing, and so
does keycloak-config-cli for the realm's own placeholders.

`KEYCLOAK_WEB_CLIENT_SECRET` is read by both the app and the realm, so
changing it and redeploying rotates it in both.

## Bring it up

Deploys normally go through `deploy/deploy.sh` (below). Under it is a
plain compose `up`, from the repo root at the commit of the env file's
`AWB_VERSION`:

```
docker compose -p awb -f deploy/compose.yml --env-file /path/to/awb.env up -d --wait
```

`--wait` returns once every service is healthy, or fails. A first start
takes about two minutes (Keycloak creates its schema, then the realm is
applied).

After the first start of an environment:

1. Keycloak created the bootstrap admin (`KEYCLOAK_ADMIN_USER`) and the
   bootstrap client keycloak-config-cli logs in with
   (`KEYCLOAK_CONFIG_CLIENT_ID`). Keycloak marks both temporary. Replace
   them, logged in to the admin console as the bootstrap admin:
   - A permanent admin user in the master realm, with the `admin` role.
   - A client for the CLI in the master realm: client authentication on,
     only the service account flow, the `admin` role on its service
     account, and the `kc-admin-api` client scope added as a default
     scope. Without that scope its tokens lack the admin API's audience
     and every call gets a 401; the bootstrap client and `admin-cli`
     have it, a new client doesn't.
   - Put the new admin and client in the env file, run `up` again and
     check `keycloak-config` exited 0, then delete the bootstrap user and
     client.

   Both are only created when the master realm is new, so this is once
   per environment. Staging has been through it.
2. Create the integrator clients by hand in realm `awb`, as in
   [authentication.md](authentication.md), "The production realm". Later
   deploys leave them alone.

## Deploys

`deploy/deploy.sh <env file> <project> <version>` deploys one version.
The version is a full commit SHA from master or a release `X.Y.Z`. The
script:

- refuses to run unless the checkout is at that version's commit (for a
  release, the commit of tag `vX.Y.Z`) with no local changes to the
  mounted files,
- pulls the images, writes the version into the env file's
  `AWB_VERSION`, and runs `up --wait`,
- restarts Caddy or RabbitMQ if their mounted file changed since the
  last deploy, since compose wouldn't,
- appends a line to `<env file>.deploys`: time, version, commit, and
  `ok` or `failed`.

A pull needs a registry login while the packages are private: `docker
login ghcr.io` with a token that has `read:packages`. CI's deploys log
in on their own.

`.github/workflows/deploy.yml` runs the script:

- Staging: after every CI run on master that passed, with that commit.
  A commit that isn't ahead of the last deploy is skipped
  (`--forward-only`), since CI runs can finish out of order.
- Any environment, any version: a manual run (Actions, Deploy, "Run
  workflow"), picking the environment and the version. This is how
  production gets a release and how a rollback is done.

Each environment has its own self-hosted runner, labelled `staging` or
`production`. To set one up on the host:

1. Repo Settings, Actions, Runners, "New self-hosted runner": follow the
   steps, and add the environment's name as a label.
2. Run it as the user that runs Docker. On Windows with Docker Desktop
   that is the logged-in user, not the service's default account, which
   can't reach Docker Desktop's engine. Start it from a shell whose PATH
   has `C:\Program Files\Git\bin` first: `shell: bash` takes the first
   `bash.exe` on the PATH, and `System32\bash.exe` is WSL's, which can't
   run the step scripts. On Linux, a user in the `docker` group.
3. In the runner directory's `.env`, set `AWB_ENV_FILE` to the
   environment's env file and `AWB_PROJECT` to its compose project, then
   restart the runner.
4. Set the repository variable `DEPLOY_ENABLED` to `true` (Settings,
   Secrets and variables, Actions, Variables). Without it the deploy
   workflow skips its job.

A self-hosted runner runs any workflow that asks for its labels,
including one a pull request from a fork edits. The repo is public, so
before registering a runner set Settings, Actions, "Fork pull request
workflows" to require approval for all outside contributors.

Anyone with write access to the repo can start a production deploy. A
required approval needs a GitHub plan that offers environment
protection on private repos.

## Rollback

A rollback is a deploy of the previous version, the last `ok` line before
the current one in `<env file>.deploys`. A failed deploy prints it. Run
the workflow by hand with that version, or check it out on the host and
run the script.

It works as long as the older version still fits what the newer one
left behind:

- Postgres: a version from before WAL-G (increment 11, step 6) runs the
  stock image without archiving, so rolling back that far leaves a gap
  in the WAL until a later deploy. The next base backup covers it.
- Flyway: the older app starts on a newer schema, because Flyway ignores
  migrations it doesn't know. The older code still has to work against
  that schema, so a column is dropped only once no version you might roll
  back to reads it.
- The realm: the older `realm-awb.json` is applied, and keycloak-config-cli
  deletes what the newer file had added. Anything assigned by hand to a
  role or group it deletes is lost, and has to be redone once a later
  deploy brings it back. Before rolling back across a realm change, check
  what the older file lacks.

## Backups

Continuously, Postgres hands every finished WAL segment to WAL-G
(`archive_command`), which compresses, encrypts and stores it in
`WALG_REPOSITORY`. A segment is finished at least once a minute while
anything is written, so a restore loses a minute or so.

Every night `deploy/backup.sh <env file> <project>`:

- dumps the `awb` and `keycloak` databases (`pg_dump`, custom format) and
  the roles (`pg_dumpall --globals-only`), reads each dump back in full,
  and stores the three files as one restic snapshot in
  `BACKUP_REPOSITORY`, tagged `dump`, with the project as the host name,
- keeps 7 daily, 4 weekly and 12 monthly dumps,
- takes a WAL-G base backup, where a point-in-time restore starts
  replaying WAL from, and keeps the last 7 with the WAL they need.

The base backup and the WAL are the real backup. The dump is the
independent one: logical, restorable with nothing but `pg_restore`, and
kept for a year.

An hour later `deploy/restore-test.sh <env file> <project>` does two
restores into throwaway Postgres containers, the same image the live one
runs, with no network:

- the latest dump, which must be under 26 hours old, so a backup that
  stopped running shows up here,
- the latest base backup with all archived WAL replayed, the way a
  point-in-time restore runs, from a read-only mount and with archiving
  off so it can't write to the live archive.

Both must have a schema no newer than live and realm `awb`. It also fails
when the live server's archiving is failing (`pg_stat_archiver`) or the
latest base backup is over 26 hours old, and prints how long each restore
took. Each restore needs free disk for a full copy of the database; at
production sizes that decides how often it can run.

The scripts need only Docker; restic runs from a pinned image and WAL-G
from the Postgres one. Other restic commands go through
`deploy/restic.sh <env file> <command...>`, which mounts the current
directory at `/work`.

### Set up an environment's backups

1. Set `BACKUP_REPOSITORY` and `WALG_REPOSITORY` to directories that
   aren't on the host's own disk (an NFS mount). `WALG_REPOSITORY` must
   be writable by uid 70, the image's postgres user.
2. Set `BACKUP_PASSWORD` to a long random value and `WALG_LIBSODIUM_KEY`
   to `openssl rand -hex 32`. Keep copies of both away from the host, in
   a password manager: they are the only keys to the backups, and the env
   file's copies go with the host.
3. Create the restic repository, once:
   `deploy/restic.sh /etc/awb/awb.env init`. The scripts never create
   one, so a share that failed to mount makes them fail instead of
   writing to the local disk.
4. Schedule both on a Linux host: copy `deploy/systemd/*.service` and
   `*.timer` to `/etc/systemd/system`, `backup.conf.example` to
   `/etc/awb/backup.conf` with the checkout deploys run from, the env
   file and the project, then
   `systemctl daemon-reload && systemctl enable --now awb-backup.timer awb-restore-test.timer`.
   They run as root; the output is in `journalctl -u awb-backup -u awb-restore-test`.

Nothing alerts on a failed run yet (production observability is on the
roadmap backlog), so for now someone has to look.

### When archiving fails

If `archive_command` keeps failing (the share is gone, full, or not
writable), Postgres keeps every WAL segment on its own volume until the
command works again. The volume fills, and then Postgres stops. The
restore test reports it; so does
`select * from pg_stat_archiver` (`failed_count`, `last_failed_wal`) and
the Postgres log. Fix the share; Postgres retries on its own and catches
up. Nothing needs restarting.

### Restore to a point in time

`deploy/restore-to.sh <env file> <project> <time | latest>`, from the
deploy checkout at the version that runs:

```
deploy/restore-to.sh /etc/awb/awb.env awb '2026-11-28 10:02:00+00'
```

It picks the newest base backup that finished before the time, stops the
app, Keycloak and Postgres, moves the data directory aside
(`$PGDATA.before-restore`), fetches the base backup, replays the WAL up to
the time and promotes. Then it redeploys the version in the env file and
takes a fresh base backup, since the server is now on a new timeline.
`latest` replays everything archived, for a lost volume or host.

Everything after the time is lost. Check the data, then delete the copy
as the script says; a second restore refuses to run while it is there.
On staging the restore itself took under a minute.

### Restore a dump

For when the WAL-G archive itself is unusable. From the deploy checkout,
at the version that runs. This replaces both databases with the
snapshot, so everything since it is lost:

```
deploy/restic.sh /etc/awb/awb.env snapshots --host awb
deploy/restic.sh /etc/awb/awb.env restore latest --host awb --tag dump --target /work/restore
compose=(docker compose -p awb -f deploy/compose.yml --env-file /etc/awb/awb.env)
"${compose[@]}" stop app keycloak
for db in awb keycloak; do
  "${compose[@]}" exec -T postgres dropdb -U awb --if-exists $db
  "${compose[@]}" exec -T postgres pg_restore -U awb -d postgres --create --exit-on-error < restore/dumps/$db.dump
done
deploy/deploy.sh /etc/awb/awb.env awb <the env file's AWB_VERSION>
```

An older snapshot: its ID from `snapshots` instead of `latest`. After
losing the Postgres volume, `up -d postgres` first: its first start
creates the `keycloak` role, and the loop restores into it. Delete
`restore/` afterwards, it holds the data and the role password hashes.

On staging's data this takes about a minute, the redeploy included.

## Staging on the developer PC

Until there is a VM, staging runs on the PC that also runs the dev stack,
side by side:

- Project `awb-staging`, so its containers and volumes never mix with
  dev's (`waybill`, the directory name).
- The env file is `%USERPROFILE%\awb-staging\staging.env`, outside the
  repo.
- Its edge is on port 8090 and `PUBLIC_URL` is
  `http://<the PC's tailnet name>:8090`, so it is reached over the
  tailnet like dev. The admin console is on `127.0.0.1:8181`, the
  RabbitMQ UI on `127.0.0.1:15673`.
- Mail goes to dev's Mailpit (`host.docker.internal:1025`, published on
  loopback for this), so verification emails show up at
  `http://localhost:8025`.

```
docker compose -p awb-staging -f deploy/compose.yml --env-file %USERPROFILE%\awb-staging\staging.env up -d --wait
```

Its runner's `.env` has `AWB_ENV_FILE` set to that file and
`AWB_PROJECT=awb-staging`.

Its backups go to `%USERPROFILE%\awb-staging\backups` and
`%USERPROFILE%\awb-staging\wal-g`, on the same disk, so they cover a
broken database but not a lost PC. Two Windows scheduled
tasks under `\AWB\` run the scripts from the runner's checkout at 02:00
and 03:00, through Git Bash, only while the user is logged in (Docker
Desktop needs that anyway), and catch up after a missed time. Their output
goes to `%USERPROFILE%\awb-staging\backup.log`. Not systemd in WSL: the
WSL distro on this PC runs its own Docker Engine, which can't see Docker
Desktop's containers.

To try a commit CI hasn't pushed, build its images locally under the
registry name, tagged as CI would, and skip the pull:

```
sha=$(git rev-parse HEAD)
docker build --build-arg COMMIT=$sha -t ghcr.io/simichanga/waybill-app:$sha backend
docker build -t ghcr.io/simichanga/waybill-keycloak:$sha keycloak
docker build -t ghcr.io/simichanga/waybill-web:$sha frontend
docker build -t ghcr.io/simichanga/waybill-postgres:$(git rev-parse HEAD:postgres) postgres
deploy/deploy.sh ~/awb-staging/staging.env awb-staging $sha --no-pull
```

## TLS

The TLS source isn't decided yet, and the edge works with either:

- A public host name in `SITE_ADDRESS` (`waybill.example.com`): Caddy gets and
  renews a Let's Encrypt certificate on its own, on ports 80 and 443.
  Needs public DNS for the name.
- A certificate from the organisation's own CA: a `tls <cert> <key>` line in
  `deploy/Caddyfile` with the files mounted.
- A load balancer in front that ends TLS: `SITE_ADDRESS=:80`, plus
  Caddy's `trusted_proxies` global option for the balancer's addresses.
  Without it Caddy replaces the balancer's `X-Forwarded-Proto: https`
  with the `http` it saw, and the app builds `http://` login redirects
  that Keycloak rejects.

None of the three has been tried yet; the first real TLS setup should
check the login round trip.

`PUBLIC_URL` must use `https://` once TLS is on. HSTS waits for that.
