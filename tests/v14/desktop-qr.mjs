// Run only from infra/test-v14.ps1 -DesktopTest. Boots the Tauri debug build against the test gateway
// (8088) and signs it in by QR: the desktop page shows the code, a phone confirms it, and the Rust side
// stores the session (DPAPI) without the secret ever reaching the WebView. Then an expired code on the
// desktop is refreshed. Data lives in %LOCALAPPDATA%\com.starhub.chat\8088 and is removed afterwards.
import { createRequire } from 'node:module'
import { pathToFileURL } from 'node:url'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { resolve, join } from 'node:path'
import { existsSync, rmSync, appendFileSync, mkdirSync } from 'node:fs'
import { setTimeout as sleep } from 'node:timers/promises'
import assert from 'node:assert/strict'

const { chromium } = createRequire(new URL('../../apps/web/package.json', import.meta.url))('playwright')
const env = process.env
assert.match(env.DB_USER ?? '', /^shv14[a-f0-9]{16}$/, 'Run through infra/test-v14.ps1')
const PORT = 8088
const TTL = Number(env.V14_QR_TTL ?? 6)
const core = 'http://127.0.0.1:8120'
const dataDir = join(env.LOCALAPPDATA, 'com.starhub.chat', String(PORT))
const shots = env.V14_SHOTS
mkdirSync(shots, { recursive: true })
const ok = (label) => console.log('  ✓ ' + label)
async function waitFor(check, label, timeout = 30000, step = 200) {
  const end = Date.now() + timeout
  while (Date.now() < end) {
    try { if (await check()) return } catch {}
    await sleep(step)
  }
  throw Error('Timed out: ' + label)
}
async function call(path, { token, body } = {}) {
  const r = await fetch(core + path, { method: body ? 'POST' : 'GET', headers: { 'X-StarHub-Client': 'web', 'Content-Type': 'application/json',
    ...(token ? { Authorization: 'Bearer ' + token } : {}) }, body: body ? JSON.stringify(body) : undefined })
  return { status: r.status, data: (await r.json().catch(() => ({}))).data }
}

rmSync(dataDir, { recursive: true, force: true })
// Vite from the desktop app's own dependencies (this file lives outside apps/desktop).
const { createServer } = await import(pathToFileURL(resolve('apps/desktop/node_modules/vite/dist/node/index.js')).href)
const vite = await createServer({ root: resolve('apps/desktop'), logLevel: 'error', server: { host: 'localhost', port: 1420, strictPort: true } })
await vite.listen()
const cdp = 30000 + Math.floor(Math.random() * 15000)
const childEnv = { ...env, STARHUB_DESKTOP_PORT: String(PORT), WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS: '--remote-debugging-port=' + cdp }
for (const k of Object.keys(childEnv)) if (/PASSWORD|SECRET|KEY|STUDENT|TOKEN/.test(k)) delete childEnv[k]
let child, browser, page
try {
  child = spawn(resolve('apps/desktop/src-tauri/target/debug/starhub-desktop.exe'), [], { env: childEnv, windowsHide: true, stdio: 'ignore' })
  await waitFor(async () => (await fetch('http://127.0.0.1:' + cdp + '/json/version')).ok, 'webview startup', 60000)
  browser = await chromium.connectOverCDP('http://127.0.0.1:' + cdp)
  const ctx = browser.contexts()[0]
  page = ctx.pages()[0] || (await ctx.waitForEvent('page'))

  // The login page opens in QR mode. The page knows the code, never the secret.
  const panel = page.locator('[data-test=qr-panel][data-state=PENDING]')
  await panel.waitFor({ timeout: 30000 })
  const code = await panel.getAttribute('data-code')
  assert.match(code, /^[0-9a-f]{32}$/)
  appendFileSync('.local/v14-values.txt', code + '\n')
  const html = await page.content()
  assert.ok(!/[0-9a-f]{64}/.test(html), 'no 64-hex secret in the page')
  await page.screenshot({ path: join(shots, 'v14-08-desktop-qr.png') })

  // A phone (API) scans and confirms; the desktop signs in.
  const phoneLogin = await call('/api/v1/auth/login', { body: { username: 'v14u500600', password: env.STARHUB_STUDENT1, campusId: 1, device: '微信小程序' } })
  const phone = { token: phoneLogin.data.accessToken }
  const scan = await call('/api/v1/auth/qr/scan', { token: phone.token, body: { code } })
  assert.equal(scan.status, 200)
  assert.equal(scan.data.device, 'Windows · 星集桌面')
  await page.locator('[data-test=qr-panel][data-state=SCANNED]').waitFor({ timeout: 10000 })
  assert.equal((await call('/api/v1/auth/qr/confirm', { token: phone.token, body: { code, approve: true } })).status, 200)
  await page.locator('.shell-bar').waitFor({ timeout: 15000 })
  assert.match(await page.locator('.who .campus').innerText(), /v14u500600/)
  assert.ok(existsSync(join(dataDir, 'session.bin')), 'session sealed on disk')
  await page.screenshot({ path: join(shots, 'v14-09-desktop-signed-in.png') })
  const devices = await call('/api/v1/me/sessions', { token: phone.token })
  assert.ok(devices.data.some((d) => d.name === 'Windows · 星集桌面'), 'desktop listed on the phone')
  ok('desktop shows a QR code (no secret in the page); the phone confirms; the desktop opens the chat shell with a sealed session')

  // Sign out; an idle code expires and the refresh button brings a new one.
  await page.getByRole('button', { name: '退出登录' }).click()
  const again = page.locator('[data-test=qr-panel][data-state=PENDING]')
  await again.waitFor({ timeout: 15000 })
  const old = await again.getAttribute('data-code')
  appendFileSync('.local/v14-values.txt', old + '\n')
  await page.locator('[data-test=qr-panel][data-state=EXPIRED]').waitFor({ timeout: (TTL + 6) * 1000 })
  await page.locator('[data-test=qr-refresh]').click()
  await page.locator('[data-test=qr-panel][data-state=PENDING]').waitFor({ timeout: 10000 })
  const renewed = await page.locator('[data-test=qr-panel]').getAttribute('data-code')
  appendFileSync('.local/v14-values.txt', renewed + '\n')
  assert.notEqual(renewed, old)
  assert.equal((await call('/api/v1/auth/qr/scan', { token: phone.token, body: { code: old } })).status, 410, 'old desktop code is dead')
  ok(`after sign-out the desktop code expires in ${TTL} s, refresh shows a new one; the old code gets 410`)
} finally {
  if (browser) await browser.close().catch(() => {})
  if (child && child.exitCode === null) { const exited = once(child, 'exit'); child.kill(); await exited }
  await vite.close()
  await sleep(800)
  rmSync(dataDir, { recursive: true, force: true })
}
