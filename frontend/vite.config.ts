import react from '@vitejs/plugin-react'
import { defineConfig } from 'vite'

// In dev the edge proxy forwards to this server (WEB_UPSTREAM, see the root
// README), so the browser stays on the stack's public URL like in compose and
// the login redirect URIs still match. HMR goes through the proxy too.
export default defineConfig({
  plugins: [react()],
  build: {
    // Vite inlines small files as data: URIs by default, which the CSP
    // (frontend/Caddyfile) blocks. Real files keep the policy at 'self'.
    assetsInlineLimit: 0,
  },
  server: {
    // IPv4 loopback: Docker Desktop's host.docker.internal reaches it, and it
    // stays off the LAN. Vite's default can end up on [::1] only.
    host: '127.0.0.1',
    port: 5173,
    strictPort: true,
    hmr: { clientPort: 80 },
  },
})
