# Developer docs: the repo's Markdown built into a static site, then served.
# The build context is the repo root, because the site includes the root
# README. Dockerfile.dockerignore next to this file narrows it to the docs.
# Same digest-pinned bases as frontend/Dockerfile; bump them together.
FROM node:24-alpine@sha256:a34ab6d7f6f4813f4d0c5469d74685604b962fbdbf5793a7bc7b4998ecb867c8 AS build
WORKDIR /repo/docs/site

COPY docs/site/package.json docs/site/package-lock.json ./
RUN npm ci

COPY README.md /repo/
COPY docs/ /repo/docs/
RUN npm run build

FROM caddy:2.11.9-alpine@sha256:0bbb055bda6793c999bde78b1b5ce3e89f829fb031af2cf50056ea1246559fee AS runtime

COPY docs/site/Caddyfile /etc/caddy/Caddyfile
COPY --from=build /repo/docs/site/.vitepress/dist /srv
