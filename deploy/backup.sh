#!/usr/bin/env bash
# The nightly backups (docs/deployment.md, "Backups"): a dump of both
# databases and the roles into the restic repository, and a WAL-G base
# backup, each with its retention.
#
#   deploy/backup.sh <env file> <compose project>
#
# The base backup is where a point-in-time restore starts replaying the
# archived WAL from. The dump is the independent copy: a logical backup
# that restores with nothing but pg_restore. Runs on the host, needs only
# Docker.
set -euo pipefail

[[ $# -eq 2 ]] || { echo "usage: deploy/backup.sh <env file> <compose project>" >&2; exit 2; }
env_file=$1
project=$2

here=$(dirname "$0")
# shellcheck source=deploy/restic.sh
source "$here/restic.sh"

postgres=$(postgres_container "$project")
dumps=$(mktemp -d)
trap 'rm -rf "$dumps"' EXIT
restic_mounts=(-v "$(host_path "$dumps"):/dumps:ro")

started=$SECONDS
echo "backup: dumping $project"
docker exec "$postgres" pg_dumpall -U awb --globals-only >"$dumps/globals.sql"
for db in awb keycloak; do
  docker exec "$postgres" pg_dump -U awb --format=custom "$db" >"$dumps/$db.dump"
  # Reading it back in full catches a file that is cut short or isn't a
  # dump, before it becomes the snapshot a restore relies on.
  docker exec -i "$postgres" pg_restore --file=/dev/null <"$dumps/$db.dump" ||
    fail "the $db dump doesn't read back"
done

# Fixed host and path, so every run lands in the same snapshot group and
# forget has something to thin out.
restic backup --host "$project" --tag dump --quiet /dumps
restic forget --host "$project" --tag dump --keep-daily 7 --keep-weekly 4 --keep-monthly 12 --prune --quiet

echo "backup: $project dumps done in $((SECONDS - started))s, $(du -sh "$dumps" | cut -f1)"

started=$SECONDS
# Over the socket as awb: the image has no postgres role. Seven base
# backups are kept, and the WAL that only older ones needed goes with them.
walg=(docker exec -u postgres -e PGHOST=/var/run/postgresql -e PGUSER=awb "$postgres")
# shellcheck disable=SC2016 # $PGDATA is the container's.
"${walg[@]}" sh -c 'wal-g backup-push "$PGDATA"'
"${walg[@]}" wal-g delete retain FULL 7 --confirm
echo "backup: $project base backup done in $((SECONDS - started))s"
