import { test, expect, type Page, type Route, type APIRequestContext } from '@playwright/test'
import { readFileSync } from 'node:fs'

// V0.8 merchant redemption and student voucher pages.
// 1) Page tests with an in-test API stub (page.route): they exercise the real Vue pages in a real
//    browser, desktop and 390px, without any backend. Enabled with STARHUB_UI_STUB=1.
// 2) Live tests against a running stack: STARHUB_V08_LIVE=1. The full claim → reveal → redeem flow
//    writes a campaign and runs only with STARHUB_WRITE_TEST=1. On the demo stack passwords come from
//    .local/*.key and campaigns are created through RuoYi; inside infra/test-v08.ps1 the passwords are
//    the run's random STARHUB_STUDENT<n> variables and campaigns go to the marketing internal API
//    (STARHUB_MARKETING_INTERNAL + STARHUB_INTERNAL_KEY), the same call RuoYi makes.

const stub = process.env.STARHUB_UI_STUB === '1'
const live = process.env.STARHUB_V08_LIVE === '1'
const FULL = 'HJKLMNPQ2345'
const viewports = [
  { name: '桌面', width: 1280, height: 860 },
  { name: '手机 390', width: 390, height: 844 },
]

type Stub = { staff: boolean; redeemKeys: string[]; limitedOnce: boolean; redeemed: boolean }

async function install(page: Page, s: Stub) {
  const json = (route: Route, status: number, data: unknown, headers: Record<string, string> = {}) =>
    route.fulfill({
      status,
      headers: { 'Content-Type': 'application/json', ...headers },
      body: JSON.stringify({ code: status, message: status === 200 ? 'OK' : 'refused', data, requestId: 'stub' }),
    })
  await page.route('**/api/v1/**', async (route) => {
    const req = route.request()
    const path = new URL(req.url()).pathname.replace('/api/v1', '')
    if (path === '/auth/refresh')
      return json(route, 200, {
        user: { id: s.staff ? '3' : '1', username: s.staff ? 'student3' : 'student1', campusId: 1, campusName: '湖畔校区' },
        accessToken: 'stub-token',
      })
    if (path === '/categories') return json(route, 200, [])
    if (path.startsWith('/search/listings'))
      return json(route, 200, { items: [], total: 0, nextCursor: null, degraded: false, reset: false })
    if (path === '/merchant/me')
      return s.staff
        ? json(route, 200, { userId: '3', shops: [{ shopId: '1', shopName: '湖畔咖啡', timezone: 'Asia/Shanghai', role: 'STAFF' }] })
        : json(route, 403, null)
    if (path === '/merchant/vouchers/preview') {
      const code = JSON.parse(req.postData() ?? '{}').code
      if (code !== FULL) return json(route, 404, null)
      return json(route, 200, {
        voucherId: '9301', campaignTitle: '免费拿铁', shopName: '湖畔咖啡', code: 'HJ••••••••45',
        status: s.redeemed ? 'REDEEMED' : 'AVAILABLE', expiresAtLocal: '2026-12-31 23:59:59',
        redeemedAtLocal: s.redeemed ? '2026-12-13 20:00:00' : null, timezone: 'Asia/Shanghai',
      })
    }
    if (path === '/merchant/vouchers/redeem') {
      s.redeemKeys.push(req.headers()['idempotency-key'])
      if (!s.limitedOnce) {
        s.limitedOnce = true
        return json(route, 429, { reason: 'RATE_LIMITED', rule: 'redeem-user', retryAfterMs: 900 }, { 'Retry-After': '1' })
      }
      s.redeemed = true
      return json(route, 200, {
        redemptionId: '77', voucherId: '9301', campaignTitle: '免费拿铁', shopId: '1', shopName: '湖畔咖啡',
        code: 'HJ••••••••45', staffUserId: '3', redeemedAtLocal: '2026-12-13 20:00:00', timezone: 'Asia/Shanghai',
        replayed: false,
      })
    }
    if (path.startsWith('/merchant/redemptions'))
      return json(route, 200, s.redeemed
        ? [{ redemptionId: '77', voucherId: '9301', campaignTitle: '免费拿铁', code: 'HJ••••••••45', staffUserId: '3',
            redeemedAtLocal: '2026-12-13 20:00:00', timezone: 'Asia/Shanghai', replayed: false }]
        : [])
    if (path === '/marketing/me/vouchers')
      return json(route, 200, [
        { id: '9301', campaignId: '93', title: '免费拿铁', shopId: '1', shopName: '湖畔咖啡', timezone: 'Asia/Shanghai',
          code: 'HJ••••••••45', status: 'AVAILABLE', state: 'ISSUED', expiresAt: '2026-12-31T15:59:59Z',
          createdAt: '2026-12-13T10:00:00Z', redeemedAt: null },
        { id: '9302', campaignId: '94', title: '半价蛋糕', shopId: '1', shopName: '湖畔咖啡', timezone: 'Asia/Shanghai',
          code: 'AB••••••••YZ', status: 'REDEEMED', state: 'REDEEMED', expiresAt: '2026-12-31T15:59:59Z',
          createdAt: '2026-12-12T10:00:00Z', redeemedAt: '2026-12-12T12:00:00Z' },
        { id: '9303', campaignId: '95', title: '旧书折扣', shopId: '2', shopName: '松林书屋', timezone: 'Asia/Shanghai',
          code: 'CD••••••••WX', status: 'EXPIRED', state: 'ISSUED', expiresAt: '2026-12-01T15:59:59Z',
          createdAt: '2026-11-12T10:00:00Z', redeemedAt: null },
      ])
    if (path === '/marketing/me/vouchers/9301/code')
      return json(route, 200, { id: '9301', code: FULL, shopName: '湖畔咖啡', timezone: 'Asia/Shanghai', expiresAt: '2026-12-31T15:59:59Z' })
    return json(route, 404, null)
  })
}

async function noHorizontalScroll(page: Page) {
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)
  expect(overflow).toBeLessThanOrEqual(1)
}

for (const viewport of viewports) {
  test(`页面（接口桩）：店员查询、429 同键退避后核销成功 · ${viewport.name}`, async ({ page }) => {
    test.skip(!stub, '设置 STARHUB_UI_STUB=1 运行页面级测试')
    await page.setViewportSize(viewport)
    const s: Stub = { staff: true, redeemKeys: [], limitedOnce: false, redeemed: false }
    await install(page, s)
    await page.goto('/#merchant')
    await expect(page.getByRole('heading', { name: '门店核销' })).toBeVisible()
    await expect(page.getByLabel('当前门店')).toHaveValue('1')
    await page.getByLabel('券码').fill('hjkl-mnpq-2345')
    await page.getByRole('button', { name: '查询' }).click()
    await expect(page.getByText('可核销')).toBeVisible()
    await expect(page.getByText('HJ••••••••45')).toBeVisible()
    await page.getByRole('button', { name: '确认核销' }).click()
    await expect(page.getByText(/秒后自动重试/)).toBeVisible()
    await expect(page.getByRole('heading', { name: '核销成功' })).toBeVisible({ timeout: 6000 })
    expect(s.redeemKeys).toHaveLength(2)
    expect(s.redeemKeys[0]).toBeTruthy()
    expect(s.redeemKeys[1]).toBe(s.redeemKeys[0])
    await expect(page.locator('.history li')).toHaveCount(1)
    await noHorizontalScroll(page)
  })

  test(`页面（接口桩）：学生券状态、部分隐藏与出示核销码 · ${viewport.name}`, async ({ page }) => {
    test.skip(!stub, '设置 STARHUB_UI_STUB=1 运行页面级测试')
    await page.setViewportSize(viewport)
    await install(page, { staff: false, redeemKeys: [], limitedOnce: true, redeemed: false })
    await page.goto('/#vouchers')
    await expect(page.locator('.voucher')).toHaveCount(3)
    await expect(page.locator('.voucher .status')).toHaveText(['可用', '已核销', '已过期'])
    await expect(page.getByText(FULL)).toHaveCount(0)
    await expect(page.getByRole('button', { name: '出示核销码' })).toHaveCount(1)
    await noHorizontalScroll(page)
    await page.getByRole('button', { name: '出示核销码' }).click()
    await expect(page.getByLabel('核销码', { exact: true })).toHaveText('HJKL MNPQ 2345')
    await noHorizontalScroll(page)
    await page.getByRole('button', { name: '完成' }).click()
    await expect(page.getByLabel('核销码', { exact: true })).toHaveCount(0)
  })
}

test('页面（接口桩）：普通学生看不到入口，直接打开核销页被拒绝', async ({ page }) => {
  test.skip(!stub, '设置 STARHUB_UI_STUB=1 运行页面级测试')
  await install(page, { staff: false, redeemKeys: [], limitedOnce: true, redeemed: false })
  await page.goto('/')
  await expect(page.getByRole('link', { name: '限量领券' })).toBeVisible()
  await expect(page.getByRole('link', { name: '门店核销' })).toHaveCount(0)
  await page.goto('/#merchant')
  await expect(page.getByRole('heading', { name: '没有核销权限' })).toBeVisible()
  await expect(page.getByLabel('券码')).toHaveCount(0)
})

// ---------------------------------------------------------------- live stack

const key = (name: string) =>
  process.env['STARHUB_' + name.toUpperCase()] ?? readFileSync('../../.local/' + name + '.key', 'utf8').trim()
const internal = process.env.STARHUB_MARKETING_INTERNAL
const headers = { 'X-StarHub-Client': 'web' }
const bearer = (t: string) => ({ ...headers, Authorization: 'Bearer ' + t })
const campusOf = (id: number) => (id === 2 ? 2 : 1)
async function token(request: APIRequestContext, id: number) {
  const r = await request.post('/api/v1/auth/login', {
    headers,
    data: { username: 'student' + id, password: key('student' + id), campusId: campusOf(id), device: 'V0.8 测试' },
  })
  expect(r.status()).toBe(200)
  return (await r.json()).data.accessToken as string
}
const adminUrl = process.env.STARHUB_ADMIN_URL || 'http://127.0.0.1:8200'
async function admin(request: APIRequestContext) {
  const r = await request.post(adminUrl + '/login', { data: { username: 'admin', password: key('admin') } })
  return (await r.json()).token as string
}
/** Creates and warms a campaign: RuoYi on the demo stack, the internal API in the isolated run. */
async function liveCampaign(request: APIRequestContext, body: Record<string, unknown>) {
  const [base, headers] = internal
    ? [internal + '/internal/marketing/campaigns', { 'X-Internal-Key': process.env.STARHUB_INTERNAL_KEY ?? '', 'X-Operator-Id': '1' }]
    : [adminUrl + '/starhub/campaigns', { Authorization: 'Bearer ' + (await admin(request)) }]
  const created = await request.post(base, { headers, data: body })
  expect(created.status()).toBe(200)
  const campaign = (await created.json()).data
  expect((await request.post(base + '/' + campaign.id + '/warmup', { headers, data: {} })).status()).toBe(200)
  return campaign
}

test('实链路：核销接口的身份、门店与幂等键边界', async ({ request }) => {
  test.skip(!live, '设置 STARHUB_V08_LIVE=1 对运行中的环境执行')
  const student = await token(request, 1)
  const staff = await token(request, 3)
  expect((await request.get('/api/v1/merchant/me')).status()).toBe(401)
  expect((await request.get('/api/v1/merchant/me', { headers: bearer(student) })).status()).toBe(403)
  const me = await request.get('/api/v1/merchant/me', { headers: bearer(staff) })
  expect(me.status()).toBe(200)
  expect((await me.json()).data.shops[0].shopId).toBe('1')
  const body = { shopId: 1, code: 'ZZZZZZZZZZZZ' }
  expect((await request.post('/api/v1/merchant/vouchers/redeem', { headers: bearer(staff), data: body })).status()).toBe(400)
  const unknown = await request.post('/api/v1/merchant/vouchers/redeem', {
    headers: { ...bearer(staff), 'Idempotency-Key': crypto.randomUUID() }, data: body,
  })
  expect(unknown.status()).toBe(404)
  const err = await unknown.json()
  expect(err.code).toBe(404)
  expect(err.data.reason).toBe('NOT_FOUND')
  expect(typeof err.requestId).toBe('string')
  expect((await request.post('/api/v1/merchant/vouchers/redeem', {
    headers: { ...bearer(student), 'Idempotency-Key': crypto.randomUUID() }, data: body,
  })).status()).toBe(403)
  const list = await (await request.get('/api/v1/marketing/me/vouchers', { headers: bearer(student) })).json()
  for (const v of list.data) expect(v.code).toMatch(/^[A-HJ-NP-Z2-9]{2}•{8}[A-HJ-NP-Z2-9]{2}$/)
})

test('实链路写入：学生领券出示码，店员页面核销，重复与跨店被拒', async ({ page, request }) => {
  test.skip(!live || process.env.STARHUB_WRITE_TEST !== '1', '需要 STARHUB_V08_LIVE=1 且 STARHUB_WRITE_TEST=1')
  test.setTimeout(120_000)
  const now = Date.now()
  const campaign = await liveCampaign(request, {
    shopId: 1, title: 'V0.8 核销 ' + now, description: 'Playwright 写入测试',
    startAt: new Date(now - 60_000).toISOString(), endAt: new Date(now + 10 * 60_000).toISOString(),
    voucherExpiresAt: new Date(now + 86_400_000).toISOString(), total: 2,
  })
  const student = await token(request, 1)
  const claim = await request.post('/api/v1/marketing/campaigns/' + campaign.id + '/claims', {
    headers: { ...bearer(student), 'Idempotency-Key': crypto.randomUUID() },
  })
  expect(claim.status()).toBe(202)
  const requestId = (await claim.json()).data.requestId
  let voucherId = ''
  for (let i = 0; i < 30 && !voucherId; i++) {
    const r = await (await request.get('/api/v1/marketing/claims/' + requestId, { headers: bearer(student) })).json()
    if (r.data?.state === 'SUCCEEDED') voucherId = r.data.voucher.id
    else await new Promise((done) => setTimeout(done, 1000))
  }
  expect(voucherId).not.toBe('')
  const code = (await (await request.get('/api/v1/marketing/me/vouchers/' + voucherId + '/code', { headers: bearer(student) })).json())
    .data.code as string
  expect(code).toMatch(/^[A-HJ-NP-Z2-9]{12}$/)

  const other = await token(request, 2)
  const foreign = await request.post('/api/v1/merchant/vouchers/redeem', {
    headers: { ...bearer(other), 'Idempotency-Key': crypto.randomUUID() }, data: { shopId: 2, code },
  })
  expect(foreign.status()).toBe(404)

  await page.goto('/')
  await page.getByLabel('所在校区').selectOption('1')
  await page.getByLabel('学生账号').fill('student3')
  await page.getByLabel('密码').fill(key('student3'))
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await page.getByRole('link', { name: '门店核销' }).click()
  await page.getByLabel('券码').fill(code)
  await page.getByRole('button', { name: '查询' }).click()
  await expect(page.getByText('可核销')).toBeVisible()
  await page.getByRole('button', { name: '确认核销' }).click()
  await expect(page.getByRole('heading', { name: '核销成功' })).toBeVisible({ timeout: 15_000 })

  const staff = await token(request, 3)
  const again = await request.post('/api/v1/merchant/vouchers/redeem', {
    headers: { ...bearer(staff), 'Idempotency-Key': crypto.randomUUID() }, data: { shopId: 1, code },
  })
  expect(again.status()).toBe(409)
  expect((await again.json()).data.reason).toBe('ALREADY_REDEEMED')
  expect((await request.get('/api/v1/marketing/me/vouchers/' + voucherId + '/code', { headers: bearer(student) })).status()).toBe(409)
  const mine = (await (await request.get('/api/v1/marketing/me/vouchers', { headers: bearer(student) })).json()).data
  expect(mine.find((v: { id: string }) => v.id === voucherId).status).toBe('REDEEMED')
})
