# Developer docs: the repo's Markdown built into a static site, then served.
# The build context is the repo root, because the site includes the root
# README. Dockerfile.dockerignore next to this file narrows it to the docs.
# Same digest-pinned bases as frontend/Dockerfile; bump them together.
FROM node:24-alpine@sha256:da569d43a16b0fb87cfd57abdbf55e8bf7175a19683ebca4328bbddb68061a4c AS build
WORKDIR /repo/docs/site

COPY docs/site/package.json docs/site/package-lock.json ./
RUN npm ci

COPY README.md /repo/
COPY docs/ /repo/docs/
RUN npm run build

FROM caddy:2.11.9-alpine@sha256:003a97808e781aa9f7e75cc2f43d34d461099031faf5e20faefb9f61126836f0 AS runtime

COPY docs/site/Caddyfile /etc/caddy/Caddyfile
COPY --from=build /repo/docs/site/.vitepress/dist /srv
