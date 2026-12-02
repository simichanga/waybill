#!/usr/bin/env bash
# Deploys one version to one environment (docs/deployment.md, "Deploys").
#
#   deploy/deploy.sh <env file> <compose project> <version> [--no-pull | --forward-only]
#
# Run from the repo root, checked out at the version's commit: the compose
# file mounts the realm, the Caddyfile and the RabbitMQ plugins from the
# checkout, so another commit would run its own files next to these images.
# The version is a full commit SHA from master or a release X.Y.Z (git tag
# vX.Y.Z). --no-pull uses images already on the host, built locally.
# --forward-only skips a commit that isn't ahead of the last deploy: CI runs
# can finish out of order, and staging shouldn't step back on its own.
set -euo pipefail

usage() {
  echo "usage: deploy/deploy.sh <env file> <compose project> <version> [--no-pull | --forward-only]" >&2
  exit 2
}

[[ $# -ge 3 && $# -le 4 ]] || usage
env_file=$1
project=$2
version=$3
pull=true
forward_only=false
case ${4:-} in
  "") ;;
  --no-pull) pull=false ;;
  --forward-only) forward_only=true ;;
  *) usage ;;
esac

fail() {
  echo "deploy: $*" >&2
  exit 1
}

[[ -f $env_file ]] || fail "no env file at $env_file"
grep -q '^AWB_VERSION=' "$env_file" || fail "$env_file has no AWB_VERSION line"

if [[ $version =~ ^[0-9a-f]{40}$ ]]; then
  commit=$version
elif [[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  commit=$(git rev-parse --verify --quiet "v$version^{commit}") || fail "no git tag v$version"
else
  fail "version must be a full commit SHA or X.Y.Z, got '$version'"
fi

[[ $(git rev-parse HEAD) == "$commit" ]] ||
  fail "checkout is at $(git rev-parse --short HEAD), not $version's commit ${commit:0:12}"
mounted=(deploy/compose.yml deploy/Caddyfile deploy/postgres keycloak/realm-awb.json rabbitmq)
git diff --quiet HEAD -- "${mounted[@]}" ||
  fail "local changes in ${mounted[*]}"
# The Postgres image is tagged by the tree of postgres/ (CI), not by commit.
# Versions from before it ran the stock image and have no such directory.
postgres_version=$(git rev-parse --verify --quiet "$commit:postgres" || true)

# One line per deploy: time, version, commit, result. Rollback reads it for
# the last version that came up.
history=$env_file.deploys
previous=$(grep ' ok$' "$history" 2>/dev/null | tail -n 1 || true)
previous_version=$(cut -d' ' -f2 <<<"$previous")
previous_commit=$(cut -d' ' -f3 <<<"$previous")

if $forward_only && [[ -n $previous_commit ]] &&
  ! git merge-base --is-ancestor "$previous_commit" "$commit" 2>/dev/null; then
  echo "deploy: $version isn't ahead of the last deploy ($previous_version), skipped"
  exit 0
fi

record() {
  echo "$(date -u +%Y-%m-%dT%H:%M:%SZ) $version $commit $1" >>"$history"
}

compose=(docker compose -p "$project" -f deploy/compose.yml --env-file "$env_file")

# The shell's AWB_VERSION wins over the env file's, so a failed pull leaves
# the env file as it was.
if $pull; then
  AWB_VERSION=$version AWB_POSTGRES_VERSION=$postgres_version "${compose[@]}" pull --quiet
fi

# The env file is the one place that says what runs, so a later hand-run
# `up` (deployment.md) keeps this version instead of an older one.
sed -i "s/^AWB_VERSION=.*/AWB_VERSION=$version/" "$env_file"
if [[ -n $postgres_version ]]; then
  if grep -q '^AWB_POSTGRES_VERSION=' "$env_file"; then
    sed -i "s/^AWB_POSTGRES_VERSION=.*/AWB_POSTGRES_VERSION=$postgres_version/" "$env_file"
  else
    echo "AWB_POSTGRES_VERSION=$postgres_version" >>"$env_file"
  fi
fi

if ! "${compose[@]}" up -d --wait --remove-orphans --pull never; then
  record failed
  echo "deploy: $version did not come up healthy." >&2
  [[ -n $previous_version ]] && echo "deploy: the last good version was $previous_version (rollback in docs/deployment.md)." >&2
  exit 1
fi

# Compose doesn't recreate a container when only a mounted file changed, and
# Caddy and RabbitMQ read theirs at start. Without a previous deploy to
# compare with, restart both to be sure.
restarted=false
restart_if_changed() {
  local service=$1 file=$2
  if [[ -z $previous_commit ]] || ! git diff --quiet "$previous_commit" HEAD -- "$file" 2>/dev/null; then
    echo "deploy: $file may have changed, restarting $service"
    "${compose[@]}" restart "$service"
    restarted=true
  fi
}
restart_if_changed caddy deploy/Caddyfile
restart_if_changed rabbitmq rabbitmq/enabled_plugins
# restart doesn't wait for health; an up with nothing to change does.
if $restarted && ! "${compose[@]}" up -d --wait --pull never; then
  record failed
  fail "$version did not come back healthy after the restart"
fi

record ok
echo "deploy: $project runs $version"
