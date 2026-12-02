-- Keycloak's own database, next to the app's. Runs only when the Postgres
-- volume is first created; an existing volume needs it once by hand (README).
CREATE DATABASE keycloak;
