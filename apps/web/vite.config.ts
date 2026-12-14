import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// V0.8: the isolated acceptance run (infra/test-v08.ps1) starts a second dev server on its own port
// against its own gateway. xfwd passes the browser address to the gateway, which trusts
// X-Forwarded-For only from loopback (this proxy) for its per-IP rate limits.
// V0.9: ws: true forwards the chat WebSocket (/api/v1/im/ws) through the same proxy, so the browser
// connects to its own origin and the gateway checks the page Origin.
const port = Number(process.env.STARHUB_WEB_PORT) || 5173
const gateway = process.env.STARHUB_GATEWAY_URL || 'http://127.0.0.1:8080'

export default defineConfig({
  // GitHub Pages serves the online demo under /starhub/.
  base: process.env.STARHUB_BASE || '/',
  plugins: [vue()],
  server: {
    cors: false,
    host: '127.0.0.1',
    port,
    strictPort: true,
    proxy: { '/api': { target: gateway, xfwd: true, ws: true } },
  },
})
