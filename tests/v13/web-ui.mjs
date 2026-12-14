// Drives the web merchant workbench (Vite dev server on 5187 against the isolated gateway): a student
// applies to open a shop, the platform approves (internal API, as RuoYi does), the new manager invites a
// classmate who joins on a phone-sized screen, then the manager reads the ledger, the ECharts report
// and drafts a campaign. Screenshots go to V13_SHOTS.
import { execFileSync } from 'node:child_process'
import { appendFileSync, mkdirSync } from 'node:fs'
import { join } from 'node:path'
import assert from 'node:assert/strict'
import { chromium } from '../../apps/web/node_modules/playwright/index.mjs'

const env = process.env
assert.match(env.DB_USER ?? '', /^shv13[a-f0-9]{16}$/, 'Run through infra/test-v13.ps1')
const shots = env.V13_SHOTS
mkdirSync(shots, { recursive: true })
const base = 'http://127.0.0.1:5187/'
const sql = (q) => execFileSync('mysql', ['--no-defaults', '--protocol=TCP', '-h127.0.0.1', '-P13306', '-u' + env.MKT_DB_USER, env.MKT_DB_USER,
  '--default-character-set=utf8mb4', '-N', '-B', '-e', q], { encoding: 'utf8', env: { ...env, MYSQL_PWD: env.MKT_DB_PASSWORD } }).trim()
const browser = await chromium.launch({ channel: process.platform === 'win32' ? 'msedge' : undefined })
const desktop = { viewport: { width: 1280, height: 860 }, deviceScaleFactor: 2 }
const phone = { viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, isMobile: true, hasTouch: true }
const shot = (page, name) => page.screenshot({ path: join(shots, name + '.png'), fullPage: true })
const ok = (label) => console.log('  ✓ ' + label)

async function signIn(username, device) {
  const context = await browser.newContext(device)
  const page = await context.newPage()
  page.on('pageerror', (e) => { throw e })
  await page.goto(base)
  await page.getByLabel('所在校区').selectOption('1')
  await page.getByLabel('学生账号').fill(username)
  await page.getByLabel('密码').fill(env.STARHUB_STUDENT1)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await page.getByRole('heading', { name: /校园市集/ }).waitFor({ timeout: 20000 })
  return page
}

// 1. Apply from the market page.
const owner = await signIn('v13u400160', desktop)
await owner.getByRole('link', { name: '商家入驻' }).click()
await owner.getByRole('heading', { name: '商家入驻' }).waitFor()
await owner.locator('[data-test=apply-name]').fill('湖畔烘焙坊')
await owner.getByLabel('经营类别').selectOption('FOOD')
await owner.locator('[data-test=apply-address]').fill('湖畔食堂一楼东侧')
await owner.locator('[data-test=apply-intro]').fill('现烤面包和蛋糕，每晚八点后半价，支持提前预订生日蛋糕。')
await owner.locator('[data-test=apply-submit]').click()
await owner.locator('[data-test=application-state]', { hasText: '审核中' }).waitFor()
await shot(owner, 'v13-01-apply')
ok('student opens 商家入驻 from the market, submits the form, sees 审核中')

// 2. Platform approval (the call RuoYi's 商家入驻审核 page makes).
const appId = sql(`SELECT id FROM merchant_application WHERE user_id=400160 AND state='PENDING'`)
const review = await fetch(`http://127.0.0.1:8136/internal/marketing/merchant-applications/${appId}/review`, {
  method: 'POST', headers: { 'X-Internal-Key': env.STARHUB_INTERNAL_KEY, 'X-Operator-Id': '1', 'Content-Type': 'application/json' },
  body: JSON.stringify({ approve: true, reason: '' }),
}).then((r) => r.json())
const shopId = review.data.shopId
await owner.reload()
await owner.locator('[data-test=tab-report]').waitFor({ timeout: 15000 })
assert.equal(await owner.getByRole('tab').count(), 5, 'manager sees 5 tabs')
ok('after approval the applicant is a manager with 5 tabs (核销, 流水, 报表, 店员, 活动)')

// 3. Invite a classmate, who joins on a 390 px screen.
await owner.locator('[data-test=tab-staff]').click()
await owner.locator('[data-test=new-invite]').click()
const code = (await owner.locator('[data-test=invite]').innerText()).trim()
assert.match(code, /^[A-HJ-NP-Z2-9]{10}$/)
appendFileSync('.local/v13-invites.txt', code + '\n')
await shot(owner, 'v13-02-invite')
const staff = await signIn('v13u400161', phone)
await staff.goto(base + '#merchant')
await staff.locator('[data-test=invite-code]').fill(code)
await staff.getByRole('button', { name: '加入' }).click()
await staff.locator('[data-test=tab-ledger]').waitFor({ timeout: 15000 })
assert.equal(await staff.getByRole('tab').count(), 2, 'staff see 核销 and 流水 only')
await shot(staff, 'v13-03-staff-joined')
await owner.locator('[data-test=new-invite]').waitFor()
await owner.reload()
await owner.locator('[data-test=tab-staff]').click()
await owner.locator('[data-test=staff-row]', { hasText: 'v13u400161' }).waitFor()
ok('manager generates a one-time code; classmate joins at 390 px and sees only 门店核销 and 核销流水')

// 4. Ledger and report over seeded redemptions (8 days, some by the new staff member).
const campaign = 6_900_001
sql(`INSERT INTO campaign(id,shop_id,campus_id,title,description,start_at,end_at,voucher_expires_at,total,remaining,state,version,created_by,updated_by,created_at,updated_at)
  VALUES(${campaign},${shopId},1,'面包第二件半价','',UTC_TIMESTAMP(3)-INTERVAL 10 DAY,UTC_TIMESTAMP(3)-INTERVAL 9 DAY,UTC_TIMESTAMP(3)+INTERVAL 30 DAY,120,0,'ENDED',1,1,1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))`)
const per = [3, 5, 2, 7, 4, 6, 9, 5]
const ALPHA = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789'
let n = 0
const vouchers = [], reds = []
per.forEach((count, d) => {
  for (let k = 0; k < count; k++) {
    n++
    const at = `UTC_TIMESTAMP(3)-INTERVAL ${8 - d} DAY-INTERVAL ${k * 13} MINUTE`
    const c = Array.from({ length: 12 }, () => ALPHA[Math.floor(Math.random() * 32)]).join('')
    vouchers.push(`(${6_910_000 + n},${campaign},${9_100_000 + n},'ui-${n}','${c}','REDEEMED',UTC_TIMESTAMP(3)+INTERVAL 30 DAY,${at},${at})`)
    reds.push(`(${6_920_000 + n},${6_910_000 + n},${campaign},${shopId},${n % 3 ? 400160 : 400161},'${'0'.repeat(64)}','ui',${at},${at})`)
  }
})
sql(`INSERT INTO voucher(id,campaign_id,user_id,request_id,code,state,expires_at,redeemed_at,created_at) VALUES ${vouchers.join(',')}`)
sql(`INSERT INTO voucher_redemption(id,voucher_id,campaign_id,shop_id,staff_user_id,key_hash,trace_id,redeemed_at,created_at) VALUES ${reds.join(',')}`)

await owner.locator('[data-test=tab-ledger]').click()
const totalText = await owner.locator('[data-test=ledger-total]').innerText()
const ledgerTotal = Number(totalText.match(/共 (\d+) 笔/)[1])
await owner.locator('[data-test=tab-report]').click()
await owner.locator('.chart svg').waitFor({ timeout: 15000 })
const reportTotal = Number(await owner.locator('[data-test=report-total]').innerText())
assert.ok(reportTotal >= per.slice(2).reduce((a, b) => a + b, 0), 'two weeks cover the seeded days')
// Same range on both tabs: the report defaults to 14 days, the ledger to 7; compare on the ledger's range.
await owner.locator('[data-test=report-from]').fill(totalText.match(/(\d{4}-\d{2}-\d{2}) 至/)[1])
await owner.locator('[data-test=report-to]').fill(totalText.match(/至 (\d{4}-\d{2}-\d{2})/)[1])
await owner.getByRole('button', { name: '查询' }).click()
await owner.waitForFunction((expected) => document.querySelector('[data-test=report-total]')?.textContent?.trim() === String(expected), ledgerTotal, { timeout: 10000 })
assert.ok(await owner.locator('.chart svg path').count() > 0, 'bars drawn')
await shot(owner, 'v13-04-report')
const phoneOwner = await browser.newContext(phone).then(async (c) => {
  await c.addCookies(await owner.context().cookies())
  return c.newPage()
})
await phoneOwner.goto(base + '#merchant')
await phoneOwner.locator('[data-test=tab-report]').click()
await phoneOwner.locator('.chart svg').waitFor({ timeout: 15000 })
await shot(phoneOwner, 'v13-05-report-390')
await staff.locator('[data-test=tab-ledger]').click()
await staff.locator('[data-test=ledger-total]').waitFor()
assert.match(await staff.locator('[data-test=ledger-total]').innerText(), /仅显示你本人/)
assert.ok(await staff.locator('[data-test=ledger-row]').count() > 0)
await shot(staff, 'v13-06-staff-ledger')
ok(`ledger total (${ledgerTotal}) equals the report total on the same range; chart drawn at 1280 and 390 px; staff ledger is own rows only`)

// 5. Campaign draft.
await owner.locator('[data-test=tab-campaigns]').click()
await owner.locator('[data-test=campaign-title]').fill('周末面包买二送一')
await owner.locator('[data-test=campaign-total]').fill('30')
await owner.locator('[data-test=campaign-submit]').click()
await owner.locator('[data-test=campaign-row]', { hasText: '周末面包买二送一' }).filter({ hasText: '草稿' }).waitFor()
await shot(owner, 'v13-07-campaign-draft')
ok('manager drafts a campaign; it is listed as 草稿·待平台预热')
await browser.close()
