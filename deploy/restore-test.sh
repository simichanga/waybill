#!/usr/bin/env bash
# Restores the backups into throwaway Postgres containers and checks they
# hold the data we expect (docs/deployment.md, "Backups"). A backup that was
# never restored is a guess.
#
#   deploy/restore-test.sh <env file> <compose project>
#
# Two restores: the latest dump with pg_restore, and the latest base backup
# with the archived WAL replayed on top, the way a point-in-time restore
# runs. Fails if the latest dump is older than a day and a bit, or if the
# live server's archiving is failing, so backups that stopped show up here.
set -euo pipefail

[[ $# -eq 2 ]] || { echo "usage: deploy/restore-test.sh <env file> <compose project>" >&2; exit 2; }
env_file=$1
project=$2

here=$(dirname "$0")
# shellcheck source=deploy/restic.sh
source "$here/restic.sh"

max_age_hours=26

postgres=$(postgres_container "$project")
# The image the live database runs, so the test follows an upgrade. No
# network and no ports: nothing can reach the restored data.
image=$(docker inspect --format '{{.Image}}' "$postgres")
out=$(mktemp -d)
scratch=awb-restore-test-$$
# -v: the image declares a volume, and each scratch container's holds a
# full, unencrypted copy of the restored data.
trap 'docker rm -fv "$scratch" >/dev/null 2>&1 || true; rm -rf "$out"' EXIT
restic_mounts=(-v "$(host_path "$out"):/out")

query() {
  docker exec "$1" psql -U "$2" -d "$3" -Atc "$4"
}

# Over TCP: the entrypoint's temporary init server only listens on the
# socket, so ready here means the real server is up.
wait_ready() {
  for _ in $(seq 1 "$2"); do
    docker exec "$1" pg_isready -q -h 127.0.0.1 -U awb 2>/dev/null && return 0
    sleep 1
  done
  docker logs --tail 20 "$1" >&2
  fail "the scratch Postgres didn't come up"
}

# Behind live is fine (a migration deployed since the backup), ahead isn't.
migrations="select coalesce(max(version::int), 0) from flyway_schema_history where success"
users="select count(*) from user_entity u join realm r on r.id = u.realm_id where r.name = 'awb'"
check_restored() {
  local what=$1 superuser=$2 restored_version live_version
  restored_version=$(query "$scratch" "$superuser" awb "$migrations")
  live_version=$(query "$postgres" awb awb "$migrations")
  ((restored_version >= 1 && restored_version <= live_version)) ||
    fail "$what: restored schema is at V$restored_version, live at V$live_version"
  [[ $(query "$scratch" "$superuser" keycloak "select count(*) from realm where name = 'awb'") == 1 ]] ||
    fail "$what: the restored Keycloak database has no realm awb"
  echo "restore-test: $what restored in $((SECONDS - started))s:" \
    "schema V$restored_version (live V$live_version)," \
    "$(query "$scratch" "$superuser" keycloak "$users") accounts (live $(query "$postgres" awb keycloak "$users"))"
}

# The dump.
started=$SECONDS
taken=$(restic snapshots --host "$project" --tag dump --latest 1 --json |
  grep -o '"time":"[^"]*"' | tail -n 1 | cut -d'"' -f4)
[[ -n $taken ]] || fail "no dump snapshots for $project"
check_age() {
  local hours=$((($(date +%s) - $(date -d "$2" +%s)) / 3600))
  ((hours <= max_age_hours)) || fail "the latest $1 is ${hours}h old (taken $2)"
}
check_age dump "$taken"

restic restore latest --host "$project" --tag dump --target /out --quiet
dumps=$out/dumps
docker run -d --name "$scratch" --network none --memory 1g \
  -e POSTGRES_USER=restore -e POSTGRES_PASSWORD="$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')" \
  -v "$(host_path "$dumps"):/dumps:ro" "$image" >/dev/null
# The dumped roles (awb, keycloak) are created as they were, since the
# superuser here is "restore".
wait_ready "$scratch" 60
docker exec "$scratch" psql -q -U restore -d postgres -v ON_ERROR_STOP=1 -f /dumps/globals.sql >/dev/null
for db in awb keycloak; do
  docker exec "$scratch" pg_restore -U restore -d postgres --create --exit-on-error "/dumps/$db.dump"
done
check_restored "dump from $taken" restore
docker rm -fv "$scratch" >/dev/null

# The base backup and the WAL. A failing archive_command keeps WAL on the
# live disk until it fills, so that is checked first.
started=$SECONDS
archiver=$(query "$postgres" awb postgres \
  "select coalesce(last_failed_time > last_archived_time, last_failed_time is not null) from pg_stat_archiver")
[[ $archiver == f ]] || fail "the live server's WAL archiving is failing (pg_stat_archiver)"
# The dump runs first each night, so a failing base backup would otherwise
# go unnoticed while this kept restoring an old one.
base_taken=$(docker exec -u postgres "$postgres" wal-g backup-list --json --detail 2>/dev/null |
  grep -o '"finish_time":"[^"]*"' | tail -n 1 | cut -d'"' -f4 || true)
[[ -n $base_taken ]] || fail "no base backups for $project"
check_age "base backup" "$base_taken"

walg_repository=$(env_value WALG_REPOSITORY)
walg_key=$(env_value WALG_LIBSODIUM_KEY)
[[ -n $walg_repository && -n $walg_key ]] || fail "$env_file needs WALG_REPOSITORY and WALG_LIBSODIUM_KEY"
# Read-only and archive_mode off: at the end of recovery the scratch server
# starts a new timeline, which must never reach the live archive.
WALG_LIBSODIUM_KEY=$walg_key docker run -d --name "$scratch" --network none --memory 1g \
  --user postgres --entrypoint sh \
  -e WALG_FILE_PREFIX=/wal-g -e WALG_LIBSODIUM_KEY -e WALG_LIBSODIUM_KEY_TRANSFORM=hex \
  -v "$(host_path "$walg_repository"):/wal-g:ro" "$image" -c '
    wal-g backup-fetch "$PGDATA" LATEST && touch "$PGDATA/recovery.signal" &&
    exec postgres -c archive_mode=off -c listen_addresses=127.0.0.1 \
      -c "restore_command=wal-g wal-fetch %f %p" -c recovery_target_action=promote' >/dev/null
wait_ready "$scratch" 600
# Ready means consistent; done means every archived segment was replayed
# and the server promoted itself.
for _ in $(seq 1 600); do
  [[ $(query "$scratch" awb postgres "select pg_is_in_recovery()") == f ]] && break
  sleep 1
done
[[ $(query "$scratch" awb postgres "select pg_is_in_recovery()") == f ]] ||
  fail "the WAL replay didn't finish"
replayed=$(docker logs "$scratch" 2>&1 | grep -o 'last completed transaction was at log time [^"]*' | tail -n 1 | cut -d' ' -f8- || true)
check_restored "base backup + WAL (last transaction ${replayed:-none replayed})" awb
