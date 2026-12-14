// Drives the built H5 client at 390 px with two people: a requester posts an errand, a runner grabs,
// picks up and delivers it, the requester sees the notices and confirms. Screenshots go to V11_SHOTS.
import { execFileSync } from 'node:child_process'
import { mkdirSync } from 'node:fs'
import { join } from 'node:path'
import assert from 'node:assert/strict'
import { chromium } from '../../apps/web/node_modules/playwright/index.mjs'

const env = process.env
assert.match(env.DB_USER ?? '', /^shv11[a-f0-9]{16}$/, 'Run through infra/test-v11.ps1')
const shots = env.V11_SHOTS
mkdirSync(shots, { recursive: true })
const base = 'http://127.0.0.1:5185/'
const sql = (q) => execFileSync('mysql', ['--no-defaults', '--protocol=TCP', '-h127.0.0.1', '-P13306', '-u' + env.DB_USER, env.DB_USER,
  '-N', '-B', '-e', q], { encoding: 'utf8', env: { ...env, MYSQL_PWD: env.DB_PASSWORD } }).trim()
sql(`INSERT INTO errand_runner(user_id,campus_id,intro,state,created_at,updated_at)
  VALUES(200591,1,'界面测试跑腿员','APPROVED',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE state='APPROVED'`)

// Same browser as the other Playwright suites: the installed Edge on Windows.
const browser = await chromium.launch({ channel: process.platform === 'win32' ? 'msedge' : undefined })
const device = { viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, isMobile: true, hasTouch: true }
const shot = (page, name) => page.screenshot({ path: join(shots, name + '.png') })
const ok = (label) => console.log('  ✓ ' + label)

async function signIn(username, password) {
  const context = await browser.newContext(device)
  const page = await context.newPage()
  page.on('pageerror', (e) => { throw e })
  await page.goto(base + '#/pages/login/index')
  await page.locator('[data-test=username] input').fill(username)
  await page.locator('[data-test=password] input').fill(password)
  await page.locator('[data-test=login]').click()
  await page.locator('[data-test=listing]').first().waitFor({ timeout: 15000 })
  return page
}
const tab = (page, path) => page.goto(base + '#/pages/' + path)

const requester = await signIn('student1', env.STARHUB_STUDENT1)
assert.ok(await requester.locator('[data-test=listing]').count() >= 5, 'market lists campus listings')
await shot(requester, 'v11-01-market')
ok('login on H5 (390 px), market shows campus listings')

const title = '帮取图书馆预约的书 ' + Date.now().toString().slice(-4)
await tab(requester, 'errands/index')
await requester.locator('[data-test=post-errand]').click()
await requester.locator('[data-test=title] input').fill(title)
await requester.locator('[data-test=pickup] input').fill('图书馆一楼服务台')
await requester.locator('[data-test=dropoff] input').fill('南区 3 号楼 302')
await requester.locator('[data-test=note] textarea').fill('预约号 V11NOTE，报学号后四位即可')
await requester.locator('[data-test=reward] input').fill('6')
await shot(requester, 'v11-02-post')
await requester.locator('[data-test=submit]').click()
await requester.locator('[data-test=state]', { hasText: '待接单' }).waitFor()
await shot(requester, 'v11-03-posted')
ok('requester posts an errand from the form, detail shows 待接单')

const runner = await signIn('v11u200591', env.STARHUB_STUDENT1)
await tab(runner, 'errands/index')
const card = runner.locator('[data-test=errand]', { hasText: title })
await card.waitFor()
await shot(runner, 'v11-04-hall')
await card.locator('[data-test=grab]').click()
await runner.locator('[data-test=state]', { hasText: '待取件' }).waitFor()
assert.ok(await runner.getByText('V11NOTE').count(), 'runner sees the note after grabbing')
await runner.locator('[data-test=deadline]').waitFor()
await shot(runner, 'v11-05-grabbed')
await runner.locator('[data-test=act-pickup]').click()
await runner.locator('[data-test=state]', { hasText: '配送中' }).waitFor()
await runner.locator('[data-test=act-deliver]').click()
await runner.locator('[data-test=state]', { hasText: '待确认' }).waitFor()
ok('runner grabs from the hall (note revealed), picks up and delivers')

await tab(requester, 'notices/index')
// student1 also requested the API-mode errands; pick this errand's notices by title.
const mineNotices = requester.locator('[data-test=notice]', { hasText: title })
await mineNotices.filter({ hasText: '已送达' }).waitFor()
assert.equal(await mineNotices.count(), 3, 'accepted, picked up, delivered')
await shot(requester, 'v11-06-notices')
await mineNotices.first().click()
await requester.locator('[data-test=act-confirm]').click()
await requester.locator('[data-test=state]', { hasText: '已完成' }).waitFor()
await shot(requester, 'v11-07-completed')
ok('requester sees 3 notices and confirms: 已完成')

const fresh = await signIn('v11u200592', env.STARHUB_STUDENT1)
await tab(fresh, 'me/index')
await fresh.locator('[data-test=intro] textarea').fill('大三，常在南区，晚上有空')
await fresh.locator('[data-test=apply]').click()
await fresh.locator('[data-test=runner-state]', { hasText: '审核中' }).waitFor()
await shot(fresh, 'v11-08-apply')
assert.equal(sql('SELECT state FROM errand_runner WHERE user_id=200592'), 'PENDING')
ok('new student applies to be a runner: 审核中 (PENDING in DB)')
await browser.close()
