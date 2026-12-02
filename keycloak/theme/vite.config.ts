import react from '@vitejs/plugin-react'
import { keycloakify } from 'keycloakify/vite-plugin'
import { defineConfig } from 'vite'

// Builds the Keycloak login theme "awb" as a jar (keycloakify build), which
// keycloak/Dockerfile copies into Keycloak's providers. Login pages only, the
// account console isn't used.
export default defineConfig({
  plugins: [
    react(),
    keycloakify({
      themeName: 'awb',
      accountThemeImplementation: 'none',
      // Keycloak 26 only, so one jar.
      keycloakVersionTargets: { '22-to-25': false, 'all-other-versions': 'awb-keycloak-theme.jar' },    }),
  ],
})
