# Postgres with WAL-G for WAL archiving and base backups (docs/deployment.md,
# "Backups"). Only binaries are added: archiving is switched on by
# deploy/compose.yml, so a scratch container from this image (the restore
# tests) doesn't archive anything.
#
# WAL-G only publishes glibc builds, and moving the data directory to a
# Debian image would change the C library its text indexes were sorted
# with, so it is built here against musl.

FROM golang:1.27-alpine@sha256:70bd7ddea8b6cbe5d6943cde279d6b67feb10cc924fb9100d1d8757c1575b280 AS build
RUN apk add --no-cache build-base git libsodium-dev

# By commit: a tag can be moved.
ARG WALG_VERSION=v3.0.9
ARG WALG_COMMIT=3e493188db28335fb93a45bd680c6ff8fc3028c1
ARG GOSU_COMMIT=29b939aa5bd4dc588af765b8248f6e39150d2565

RUN git init -q /wal-g && cd /wal-g \
    && git fetch -q --depth 1 https://github.com/wal-g/wal-g.git "$WALG_COMMIT" \
    && git checkout -q FETCH_HEAD
WORKDIR /wal-g
# Fixed versions of what the image scan finds in this release's modules.
# Drop these once a WAL-G release ships them.
RUN go get github.com/go-jose/go-jose/v4@v4.1.6 golang.org/x/net@v0.62.0 google.golang.org/grpc@v1.83.2
# libsodium for client-side encryption: the archive lands on a share other
# hosts can read. GOEXPERIMENT as in WAL-G's own Makefile. Without VCS
# stamping: from a bare commit Go stamps a v0.0.0 pseudo-version, which the
# image scan reads as older than a 2021 fix (CVE-2021-38599, fixed in 1.1).
RUN cd main/pg && CGO_ENABLED=1 GOEXPERIMENT=jsonv2 go build -trimpath -buildvcs=false -tags libsodium \
    -ldflags "-s -w -X github.com/wal-g/wal-g/cmd/pg.walgVersion=$WALG_VERSION -X github.com/wal-g/wal-g/cmd/pg.gitRevision=$WALG_COMMIT" \
    -o /out/wal-g .

# The base image's gosu (the entrypoint's privilege drop) is the same 1.20
# release built with an old Go; rebuilt with this one.
RUN git init -q /gosu && cd /gosu \
    && git fetch -q --depth 1 https://github.com/tianon/gosu.git "$GOSU_COMMIT" \
    && git checkout -q FETCH_HEAD \
    && CGO_ENABLED=0 go build -trimpath -ldflags "-s -w" -o /out/gosu .

FROM postgres:18-alpine@sha256:0115267ab5a509022df9319c77be365cef335adb71556c75f60f5360ee247e71
# Fixes Alpine has that the Postgres image isn't rebuilt with yet.
RUN apk add --no-cache libsodium     && apk upgrade --no-cache libxml2 busybox busybox-binsh ssl_client libcrypto3 libssl3
COPY --from=build /out/wal-g /out/gosu /usr/local/bin/
