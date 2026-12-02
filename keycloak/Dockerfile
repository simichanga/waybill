# Keycloak with the AWB login theme. See docs/architecture.md, "User accounts".
# Digest-pinned so a rebuild gets the same base; bump both by hand. The
# Keycloak tag must match KEYCLOAK_IMAGE in backend/pom.xml, and
# KEYCLOAK_CONFIG_CLI_IMAGE there must be the config-cli build for the same
# Keycloak minor.

# Theme build: keycloakify packages the Vite build into a jar with Maven.
FROM node:24-alpine@sha256:a34ab6d7f6f4813f4d0c5469d74685604b962fbdbf5793a7bc7b4998ecb867c8 AS theme
RUN apk add --no-cache maven openjdk21-jdk
WORKDIR /theme

COPY theme/package.json theme/package-lock.json ./
RUN npm ci

COPY theme/ .
RUN npm run build-keycloak-theme

FROM quay.io/keycloak/keycloak:26.8.2@sha256:7e66a96e4739239070aeaf72e4c5decf0f7f682cfc725b9f7ea2b336eaba38b3 AS runtime

COPY --from=theme /theme/dist_keycloak/awb-keycloak-theme.jar /opt/keycloak/providers/

# Built once here so staging and production start with --optimized instead of
# re-augmenting on every start. These are the build-time options; everything
# else (hostname, database URL, secrets) is set at runtime. Dev compose runs
# start-dev on this same image, which rebuilds for itself.
ENV KC_DB=postgres
ENV KC_HEALTH_ENABLED=true
ENV KC_HTTP_RELATIVE_PATH=/auth
# One Keycloak per environment for now. The default (clustered) cache made a
# replaced container look like a split brain to the new one. Clustering comes
# back with more than one node, which means a new image anyway.
ENV KC_CACHE=local
RUN /opt/keycloak/bin/kc.sh build

CMD ["start", "--optimized"]
