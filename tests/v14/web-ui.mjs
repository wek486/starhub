// Drives the web page (Vite on 5188) and the mobile H5 build (5189) against the isolated gateway:
// QR sign-in on the computer confirmed on the phone, the notification bell and page, an expiring code,
// the phone's device list removing the computer, and the phone's notification page. Screenshots go to
// V14_SHOTS.
import { appendFileSync, mkdirSync } from 'node:fs'
import { join } from 'node:path'
import assert from 'node:assert/strict'
import { chromium } from '../../apps/web/node_modules/playwright/index.mjs'

const env = process.env
assert.match(env.DB_USER ?? '', /^shv14[a-f0-9]{16}$/, 'Run through infra/test-v14.ps1')
const shots = env.V14_SHOTS
mkdirSync(shots, { recursive: true })
const web = 'http://127.0.0.1:5188/'
const h5 = 'http://127.0.0.1:5189/'
const TTL = Number(env.V14_QR_TTL ?? 6)
const browser = await chromium.launch({ channel: process.platform === 'win32' ? 'msedge' : undefined })
const desktop = { viewport: { width: 1280, height: 860 }, deviceScaleFactor: 2 }
const phoneSize = { viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, isMobile: true, hasTouch: true }
const shot = (page, name, fullPage = true) => page.screenshot({ path: join(shots, name + '.png'), fullPage })
const ok = (label) => console.log('  ✓ ' + label)
const remember = (v) => appendFileSync('.local/v14-values.txt', v + '\n')
// uni.showToast stays ~1.5 s and survives a page change; keep it out of the screenshots.
const toastGone = (page) => page.waitForFunction(() => ![...document.querySelectorAll('uni-toast')].some((t) => getComputedStyle(t).display !== 'none' && t.getClientRects().length > 0), null, { timeout: 5000 })

async function webPage() {
  const context = await browser.newContext(desktop)
  const page = await context.newPage()
  page.on('pageerror', (e) => { throw e })
  await page.goto(web)
  await page.getByRole('heading', { name: '登录校园市集' }).waitFor({ timeout: 20000 })
  return page
}
async function phoneSignIn(username) {
  const context = await browser.newContext(phoneSize)
  const page = await context.newPage()
  page.on('pageerror', (e) => { throw e })
  await page.goto(h5 + '#/pages/login/index')
  await page.locator('[data-test=username] input').fill(username)
  await page.locator('[data-test=password] input').fill(env.STARHUB_STUDENT1)
  await page.locator('[data-test=login]').click()
  await page.locator('[data-test=listing]').first().waitFor({ timeout: 15000 })
  return page
}
async function qrCode(page) {
  await page.locator('[data-test=mode-qr]').click()
  const panel = page.locator('[data-test=qr-panel][data-state=PENDING]')
  await panel.waitFor({ timeout: 15000 })
  const code = await panel.getAttribute('data-code')
  assert.match(code, /^[0-9a-f]{32}$/)
  remember(code)
  return code
}

// 1. The computer shows a QR code; the phone opens it (the H5 build has no camera: the code comes in the URL).
const computer = await webPage()
const code = await qrCode(computer)
assert.ok(await computer.locator('.qr-image svg').count(), 'QR drawn as SVG')
await shot(computer, 'v14-01-web-qr', false)
const phone = await phoneSignIn('v14u500500')
await phone.goto(h5 + '#/pages/qr/index?c=' + code)
await phone.locator('[data-test=qr-device]').waitFor({ timeout: 15000 })
assert.match(await phone.locator('[data-test=qr-device]').innerText(), /^电脑 · Edge · 扫码$/)
await computer.locator('[data-test=qr-panel][data-state=SCANNED]').waitFor({ timeout: 10000 })
assert.match(await computer.locator('[data-test=qr-status]').innerText(), /v1\*\*\*0 已扫码/)
await shot(phone, 'v14-02-phone-confirm')
ok('computer shows a QR code; the phone scans it and sees “电脑 · Edge · 扫码”; the computer shows the masked scanner')

// 2. Confirm on the phone: the computer is signed in, with a notice about it.
await phone.locator('[data-test=qr-approve]').click()
await phone.locator('[data-test=qr-result]', { hasText: '已确认登录' }).waitFor()
await computer.getByRole('heading', { name: /校园市集/ }).waitFor({ timeout: 15000 })
assert.equal(await computer.getByRole('link', { name: '个人中心' }).innerText(), 'v14u500500') // V0.24: header opens 个人中心
await computer.locator('[data-test=notice-badge]').waitFor({ timeout: 10000 })
await computer.locator('[data-test=notice-link]').click()
const row = computer.locator('[data-test=notice-row][data-kind=SECURITY]', { hasText: '扫码登录了新设备' })
await row.waitFor()
await shot(computer, 'v14-03-web-notices')
await row.locator('button').click()
await computer.getByRole('heading', { name: '登录设备' }).waitFor() // V0.24: #account/security
const devices = computer.locator('[data-test=device]')
await devices.filter({ hasText: '电脑 · Edge · 扫码' }).waitFor()
assert.ok(await devices.count() >= 2, 'phone and computer listed')
await shot(computer, 'v14-04-web-devices', false)
ok('phone confirms; the computer enters the market, the bell shows the security notice, which opens 登录设备')

// 3. An unused code expires on screen and can be refreshed.
const idle = await webPage()
const first = await qrCode(idle)
await idle.locator('[data-test=qr-panel][data-state=EXPIRED]').waitFor({ timeout: (TTL + 6) * 1000 })
await idle.locator('[data-test=qr-refresh]').waitFor()
await shot(idle, 'v14-05-web-expired', false)
await idle.locator('[data-test=qr-refresh]').click()
const fresh = idle.locator('[data-test=qr-panel][data-state=PENDING]')
await fresh.waitFor()
const second = await fresh.getAttribute('data-code')
remember(second)
assert.notEqual(second, first)
// The phone is still on the result page from step 2.
await phone.locator('[data-test=qr-again]').click()
await phone.locator('[data-test=qr-input] input').fill('starhub:qr:' + first)
await phone.locator('[data-test=qr-claim]').click()
await phone.getByText('二维码已过期，请刷新').waitFor({ timeout: 8000 })
ok(`an unused code turns into 已失效 after ${TTL} s; refresh gives a new one; the phone is told the old one expired`)

// 4. The phone lists devices and removes the computer; the computer falls back to the login page.
await phone.goto(h5 + '#/pages/me/index')
await phone.locator('[data-test=me-unread]').waitFor({ timeout: 15000 })
await phone.goto(h5 + '#/pages/account/security') // V0.24: devices moved to 账号与安全
await phone.locator('[data-test=device]').first().waitFor({ timeout: 15000 })
const target = phone.locator('[data-test=device]', { hasText: '电脑 · Edge · 扫码' })
await target.waitFor()
await toastGone(phone)
await shot(phone, 'v14-06-phone-devices')
await target.locator('[data-test=device-remove]').click()
await phone.locator('.uni-modal__btn_primary').click()
await target.waitFor({ state: 'detached', timeout: 10000 })
await computer.reload()
await computer.getByRole('heading', { name: '登录校园市集' }).waitFor({ timeout: 15000 })
ok('the phone removes 电脑 · Edge · 扫码 from 登录设备; the computer is back at the login page')

// 5. The phone's notification center.
await phone.goto(h5 + '#/pages/notices/index')
await phone.locator('[data-test=notice]').first().waitFor({ timeout: 15000 })
assert.ok(await phone.locator('[data-test=notice][data-kind=SECURITY]').count() >= 2, 'password and QR sign-ins')
await toastGone(phone)
await shot(phone, 'v14-07-phone-notices')
await phone.locator('[data-test=read-all]').click()
await phone.getByText('没有未读').waitFor()
await phone.locator('[data-test=kind-ORDER]').click()
await phone.getByText('暂时没有通知').waitFor()
ok('phone notification page lists the sign-ins, marks all read, filters by kind')

await browser.close()
