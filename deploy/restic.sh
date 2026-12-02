#!/usr/bin/env bash
# shellcheck disable=SC2154
# restic against the environment's backup repository. Sourced by backup.sh
# and restore-test.sh after they set env_file; run directly by hand
# (docs/deployment.md, "Backups"):
#
#   deploy/restic.sh <env file> <restic command...>
#
# By hand, the current directory is mounted at /work, so a restore can
# target /work/<dir>.

# Pinned like the other images: the repository format is what restores rely on.
RESTIC_IMAGE=restic/restic:0.19.1@sha256:136600b6ff6843d61d355f7f71f460a166429f35de6fd11b568fece3c9a4d510

by_hand=false
if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
  set -euo pipefail
  [[ $# -ge 2 ]] || { echo "usage: deploy/restic.sh <env file> <restic command...>" >&2; exit 2; }
  by_hand=true
  env_file=$1
  shift
fi

# Git Bash on Windows (staging on the developer PC): docker needs Windows
# paths for mounts, and MSYS mustn't rewrite container paths like /repo.
# Elsewhere restic runs as the calling user, so the repository and restored
# files belong to it.
if command -v cygpath >/dev/null; then
  export MSYS_NO_PATHCONV=1
  host_path() { cygpath -m "$1"; }
  restic_user=()
else
  host_path() { echo "$1"; }
  restic_user=(--user "$(id -u):$(id -g)")
fi

fail() {
  echo "${0##*/}: $*" >&2
  exit 1
}

[[ -f $env_file ]] || fail "no env file at $env_file"

# Only the keys asked for: the env file isn't shell syntax.
env_value() {
  grep -m1 "^$1=" "$env_file" | cut -d= -f2- || true
}

backup_repository=$(env_value BACKUP_REPOSITORY)
backup_password=$(env_value BACKUP_PASSWORD)
[[ -n $backup_repository && -n $backup_password ]] ||
  fail "$env_file needs BACKUP_REPOSITORY and BACKUP_PASSWORD"
# Only an init by hand creates one: an NFS share that failed to mount
# would otherwise get a fresh, empty repository on the local disk.
if ! { $by_hand && [[ ${1:-} == init ]]; }; then
  [[ -f $backup_repository/config ]] ||
    fail "no restic repository at $backup_repository (deployment.md, \"Backups\")"
fi

# Each caller sets the extra mounts it needs (-v host:container).
restic_mounts=()
restic() {
  # The password goes through the environment, not the command line, so it
  # doesn't show up in ps.
  RESTIC_PASSWORD=$backup_password docker run --rm -i -e RESTIC_PASSWORD \
    "${restic_user[@]}" \
    -v "$(host_path "$backup_repository"):/repo" "${restic_mounts[@]}" \
    "$RESTIC_IMAGE" -r /repo --cache-dir /tmp/restic-cache "$@"
}

postgres_container() {
  local id
  id=$(docker ps -q --filter "label=com.docker.compose.project=$1" --filter label=com.docker.compose.service=postgres)
  [[ -n $id ]] || fail "no running postgres in project $1"
  echo "$id"
}

if $by_hand; then
  restic_mounts=(-v "$(host_path "$PWD"):/work")
  restic "$@"
fi
