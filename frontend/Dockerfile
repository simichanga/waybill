# Build stage: lockfile first so a source-only change reuses the npm ci layer.
# Digest-pinned so a rebuild gets the same base; bump both by hand.
FROM node:24-alpine@sha256:da569d43a16b0fb87cfd57abdbf55e8bf7175a19683ebca4328bbddb68061a4c AS build
WORKDIR /app

COPY package.json package-lock.json ./
RUN npm ci

COPY . .
RUN npm run build

# Runtime stage: static files and a web server, no Node.
FROM caddy:2.11.9-alpine@sha256:003a97808e781aa9f7e75cc2f43d34d461099031faf5e20faefb9f61126836f0 AS runtime
# Alpine has the busybox and OpenSSL fixes; the Caddy image isn't rebuilt with them yet.
RUN apk upgrade --no-cache busybox busybox-binsh ssl_client libcrypto3 libssl3

COPY Caddyfile /etc/caddy/Caddyfile
COPY --from=build /app/dist /srv
