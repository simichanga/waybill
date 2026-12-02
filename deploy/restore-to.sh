#!/usr/bin/env bash
# Restores the live database to a point in time from WAL-G's base backups
# and archived WAL (docs/deployment.md, "Restore to a point in time").
#
#   deploy/restore-to.sh <env file> <compose project> <time | latest>
#
# The time is anything Postgres reads as a timestamp, with its zone
# ("2026-11-28 10:02:00+00"); latest replays everything archived. Run from
# the deploy checkout at the version that runs. Everything after the target
# is lost; the current data directory is kept beside the new one until
# deleted by hand.
set -euo pipefail

[[ $# -eq 3 ]] || { echo "usage: deploy/restore-to.sh <env file> <compose project> <time | latest>" >&2; exit 2; }
env_file=$1
project=$2
target=$3

fail() {
  echo "restore-to: $*" >&2
  exit 1
}

[[ -f $env_file ]] || fail "no env file at $env_file"
version=$(grep -m1 '^AWB_VERSION=' "$env_file" | cut -d= -f2-)
compose=(docker compose -p "$project" -f deploy/compose.yml --env-file "$env_file")

# The newest base backup that finished before the target: WAL only
# replays forward from one.
backups=$("${compose[@]}" exec -T -u postgres postgres wal-g backup-list --json --detail 2>/dev/null |
  grep -o '"backup_name":"[^"]*"\|"finish_time":"[^"]*"' | cut -d'"' -f4 | paste - -)
[[ -n $backups ]] || fail "no base backups"
if [[ $target == latest ]]; then
  backup=$(tail -n 1 <<<"$backups" | cut -f1)
  recovery_target=""
else
  target_epoch=$(date -d "$target" +%s) || fail "can't read '$target' as a time"
  backup=""
  while IFS=$'\t' read -r name finished; do
    if (($(date -d "$finished" +%s) <= target_epoch)); then backup=$name; fi
  done <<<"$backups"
  [[ -n $backup ]] || fail "no base backup finished before $target"
  recovery_target="recovery_target_time = '$target'"
fi
echo "restore-to: from $backup${recovery_target:+, to $target}"

# Checked before anything stops: a copy left by an earlier restore.
# shellcheck disable=SC2016 # expanded inside the container
"${compose[@]}" exec -T postgres sh -c '[ ! -e "$PGDATA.before-restore" ]' ||
  fail "an earlier restore's copy is still there (deployment.md, \"Restore to a point in time\")"

"${compose[@]}" stop app keycloak postgres
# Root for the rename, since PGDATA's parent belongs to root; the rest as
# the postgres user.
# shellcheck disable=SC2016 # expanded inside the container
"${compose[@]}" run --rm --no-deps -T --entrypoint sh -e TARGET="$recovery_target" -e BACKUP="$backup" postgres -c '
  set -e
  [ ! -e "$PGDATA.before-restore" ] || { echo "$PGDATA.before-restore exists, delete it first" >&2; exit 1; }
  mv "$PGDATA" "$PGDATA.before-restore"
  install -d -o postgres -g postgres -m 700 "$PGDATA"
  exec gosu postgres sh -c "
    set -e
    wal-g backup-fetch \"\$PGDATA\" \"\$BACKUP\"
    touch \"\$PGDATA/recovery.signal\"
    {
      echo \"restore_command = '"'"'wal-g wal-fetch %f %p'"'"'\"
      echo \"recovery_target_action = promote\"
      [ -z \"\$TARGET\" ] || echo \"\$TARGET\"
    } >>\"\$PGDATA/postgresql.auto.conf\""'

"${compose[@]}" up -d --wait postgres
until [[ $("${compose[@]}" exec -T postgres psql -U awb -d postgres -Atc 'select pg_is_in_recovery()') == f ]]; do
  sleep 2
done
"${compose[@]}" exec -T postgres psql -q -U awb -d postgres \
  -c 'alter system reset restore_command' -c 'alter system reset recovery_target_time' \
  -c 'alter system reset recovery_target_action' -c 'select pg_reload_conf()' >/dev/null
"${compose[@]}" logs postgres 2>&1 | grep -E 'recovery stopping|last completed transaction|selected new timeline' | tail -n 3 || true

bash deploy/deploy.sh "$env_file" "$project" "$version" --no-pull
# The restored server is on a new timeline; a fresh base backup is where
# the next restore starts.
bash deploy/backup.sh "$env_file" "$project"
echo "restore-to: done. Check the data, then delete the old copy:"
echo "  ${compose[*]} exec -u root postgres sh -c 'rm -rf \"\$PGDATA.before-restore\"'"
