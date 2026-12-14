import { defineConfig } from '@playwright/test'
export default defineConfig({
  testDir: './tests',
  use: {
    // V0.8: test-v08.ps1 points this at its isolated dev server.
    baseURL: process.env.STARHUB_WEB_URL || 'http://127.0.0.1:5173',
    channel: process.platform === 'win32' ? 'msedge' : undefined,
  },
})
