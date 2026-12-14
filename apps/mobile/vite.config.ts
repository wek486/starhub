import { defineConfig } from 'vite'
import uni from '@dcloudio/vite-plugin-uni'

// H5 dev server proxies the API to the gateway so the page stays same-origin (the refresh cookie and
// Core's Sec-Fetch-Site check both rely on it). The mini program calls VITE_API_BASE directly.
const gateway = process.env.STARHUB_GATEWAY_URL ?? 'http://127.0.0.1:8080'
export default defineConfig({
  plugins: [uni()],
  server: {
    host: '127.0.0.1',
    port: Number(process.env.STARHUB_MOBILE_PORT ?? 5176),
    proxy: { '/api': { target: gateway, changeOrigin: false } },
  },
})
