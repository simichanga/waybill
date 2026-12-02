# Disaster recovery

What we protect, what we are allowed to lose, and how we get back. The
targets are decided, not measured. How the backups run and how to
restore is in [deployment.md](deployment.md), "Backups".

See also: [architecture.md](architecture.md) for how the pieces fit,
[roadmap.md](roadmap.md) for when this gets built.

## What lives where

| Data | Where | Lose it and... | Protect by |
|---|---|---|---|
| Business data (shipments, tracking events) | Postgres, app database | The business is gone | Backups, tested restores |
| Accounts, realm settings | Postgres, Keycloak database | Nobody can log in, accounts must re-register | Backups, realm export in git |
| Sessions | Redis | Signed-in browsers must log in again | Nothing: accepted loss |
| Rate-limit counters | Redis | Limits reset for a window | Nothing: accepted loss |
| Queued messages | RabbitMQ | Scan events in flight vanish | Persistent messages on quorum queues, publisher confirms, ack after commit |
| Secrets (client secrets, DB passwords) | `.env` today | Stack won't start, or tokens must be reissued | A secret store (increment 10) |
| Metrics, traces | Prometheus, Zipkin | Lose history, not function | Nothing: accepted loss |

Keycloak and the app share one Postgres server but not one database.
Backups must cover both.

## Targets (confirmed)

The target is production-grade recovery, so the design assumes
continuous WAL archiving with point-in-time recovery, not nightly dumps.

- RPO, how much recent data we can afford to lose: 5 minutes
- RTO, how long we can afford to be down: 1 hour, for a host or database
  failure. Promoting the hot standby is what meets it.
- Restore from backup (corruption, human error): RTO 4 hours. At 2-3 TB
  hot a point-in-time restore takes hours, so the standby, not the
  backup, carries the 1 hour target. A restore test measures the real
  number.

A nightly dump alone would give an RPO of up to a day, which is why it is
only the first step below. Zero data loss would need synchronous
replication and is not required.

## What exists today

- Compose volumes keep Postgres and Keycloak data across a rebuild. That
  protects against a container restart, not against losing the volume or
  the machine.
- The dev realm is a file in git, so realm settings can be rebuilt. User
  accounts created since are only in the database.
- Staging and production (increment 11): WAL-G archives every WAL
  segment as it finishes, at least once a minute while anything is
  written, and takes a nightly base backup, so any point in time since
  the oldest kept base backup can be restored. RPO is about a minute,
  inside the 5 minute target.
- A nightly dump of both databases and the roles into a restic
  repository, kept for a year: the independent copy if the WAL archive
  is unusable.
- A daily restore test restores both into throwaway containers, and
  fails when the latest dump is more than a day old or the live server's
  archiving is failing. A point-in-time restore and a dump restore were
  both run by hand on staging ([deployment.md](deployment.md)).
- Staging's repository is on the same PC, so it covers a broken
  database, not a lost host. Production's goes to an NFS share or
  another host.
- The restic password and the WAL-G key are the only keys to the
  backups. Copies have to live away from the host (a password manager),
  or losing the host loses the backups with it. The restore test can't
  catch a missing copy: it reads the same env file.
- Nothing alerts when a backup or restore test fails yet.

## The plan

1. Postgres: continuous WAL archiving plus periodic base backups to
   storage off the host, with retention, so any point in time can be
   restored. Both databases are in the same cluster, so one setup covers
   both. Done in increment 11 (WAL-G), with a nightly `pg_dump` kept
   beside it.
2. Restore test: restore the latest dump into a scratch instance on a
   schedule and run a smoke check against it. A backup that was never
   restored is a guess. Done in increment 11, for the dumps and for a
   base backup with the WAL replayed.
3. Keycloak: the database backup is the source of truth for accounts. Keep
   realm configuration in git and rebuild from it.
4. Redis and RabbitMQ: no backups. Make queues durable and have producers
   wait for confirms, so a broker restart doesn't lose scan events.
5. Single points of failure to remove when it matters: single-instance
   Postgres, Redis and RabbitMQ (see the backlog).
6. A runbook for each failure above: who does what, in which order, how to
   tell it worked. Written when the matching piece exists.

## Prevention

- Graceful shutdown and liveness/readiness probes already exist so a
  redeploy doesn't drop requests.
- Rate limiting and the fail-open design keep a Redis outage from
  becoming an API outage.
- Migrations are forward-only, reviewed, and run before the new version
  takes traffic (decided with the migrations tool).
- Image tagging and rollback come with increment 11.
