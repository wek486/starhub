import { test, expect, type APIRequestContext, type Page } from '@playwright/test'
import { readFileSync } from 'node:fs'

// V0.7 checks against the running demo stack. Read-only by default. The full claim flow creates a
// small campaign in starhub_marketing and runs only with STARHUB_WRITE_TEST=1.
const key = (name: string) => readFileSync('../../.local/' + name + '.key', 'utf8').trim()
const headers = { 'X-StarHub-Client': 'web' }
const bearer = (t: string) => ({ ...headers, Authorization: 'Bearer ' + t })
const campusOf = (id: number) => (id === 2 ? 2 : 1)

async function token(request: APIRequestContext, id: number) {
  const r = await request.post('/api/v1/auth/login', {
    headers,
    data: { username: 'student' + id, password: key('student' + id), campusId: campusOf(id), device: 'V0.7 测试' },
  })
  expect(r.status()).toBe(200)
  return (await r.json()).data.accessToken as string
}
async function admin(request: APIRequestContext, name: 'admin' | 'observer') {
  const r = await request.post('http://127.0.0.1:8200/login', { data: { username: name, password: key(name) } })
  const body = await r.json()
  expect(body.code).toBe(200)
  return body.token as string
}
async function signIn(page: Page, id: number) {
  await page.goto('/')
  await page.getByLabel('所在校区').selectOption(String(campusOf(id)))
  await page.getByLabel('学生账号').fill('student' + id)
  await page.getByLabel('密码').fill(key('student' + id))
  await page.getByRole('button', { name: '登录', exact: true }).click()
}
async function signOut(page: Page) {
  await page.getByRole('button', { name: '登录设备' }).click()
  await page.getByText('退出当前设备').click()
  await expect(page.getByLabel('学生账号')).toBeVisible()
}

test('活动中心接口：鉴权、幂等键和不存在的活动', async ({ request }) => {
  expect((await request.get('/api/v1/marketing/campaigns')).status()).toBe(401)
  const t = await token(request, 1)
  const list = await request.get('/api/v1/marketing/campaigns', { headers: bearer(t) })
  expect(list.status()).toBe(200)
  const data = (await list.json()).data
  expect(data.viewerId).toBe('1')
  expect(Array.isArray(data.items)).toBe(true)
  expect(Date.parse(data.serverTime)).toBeGreaterThan(0)
  const noKey = await request.post('/api/v1/marketing/campaigns/1/claims', { headers: bearer(t) })
  expect(noKey.status()).toBe(400)
  const missing = await request.post('/api/v1/marketing/campaigns/1/claims', {
    headers: { ...bearer(t), 'Idempotency-Key': crypto.randomUUID() },
  })
  expect([404, 503]).toContain(missing.status())
  const noOrigin = await request.post('/api/v1/marketing/campaigns/1/claims', {
    headers: { Authorization: 'Bearer ' + t, 'Idempotency-Key': crypto.randomUUID() },
  })
  expect(noOrigin.status()).toBe(403)
  expect((await request.get('/api/v1/marketing/claims/1.' + '0'.repeat(32), { headers: bearer(t) })).status()).toBe(404)
  expect((await request.get('/api/v1/marketing/me/vouchers', { headers: bearer(t) })).status()).toBe(200)
  await request.post('/api/v1/auth/logout', { headers: bearer(t) })
  expect((await request.get('/api/v1/marketing/me/vouchers', { headers: bearer(t) })).status()).toBe(401)
})

test('若依活动管理需要权限码', async ({ request }) => {
  const observer = await admin(request, 'observer')
  const denied = await request.get('http://127.0.0.1:8200/starhub/campaigns', {
    headers: { Authorization: 'Bearer ' + observer },
  })
  const body = await denied.json().catch(() => ({ code: denied.status() }))
  expect(body.code).toBe(403)
  const root = await admin(request, 'admin')
  const allowed = await request.get('http://127.0.0.1:8200/starhub/campaigns', {
    headers: { Authorization: 'Bearer ' + root },
  })
  expect(allowed.status()).toBe(200)
  expect(Array.isArray((await allowed.json()).data)).toBe(true)
})

for (const viewport of [
  { name: '桌面', width: 1280, height: 860 },
  { name: '手机 390', width: 390, height: 844 },
]) {
  test('活动中心入口与我的优惠券 · ' + viewport.name, async ({ page }) => {
    await page.setViewportSize(viewport)
    await signIn(page, 1)
    await page.getByRole('link', { name: '限量领券' }).click()
    await expect(page.getByRole('heading', { name: '限量领券' })).toBeVisible()
    await expect(page.getByText(/正在加载|本校暂时没有|余/).first()).toBeVisible()
    await page.getByRole('link', { name: '我的优惠券' }).click()
    await expect(page.getByRole('heading', { name: '我的优惠券' })).toBeVisible()
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)
    expect(overflow).toBeLessThanOrEqual(1)
    await page.screenshot({ path: '../../.local/v07-' + (viewport.width < 500 ? 'mobile' : 'desktop') + '.png' })
    await signOut(page)
  })
}

test('写入：管理员建活动并预热，学生领取、排队到到账、跨校不可见', async ({ page, request }) => {
  test.skip(process.env.STARHUB_WRITE_TEST !== '1', '设置 STARHUB_WRITE_TEST=1 才会在演示库创建活动')
  test.setTimeout(90_000)
  const root = { Authorization: 'Bearer ' + (await admin(request, 'admin')) }
  const now = Date.now()
  const created = await request.post('http://127.0.0.1:8200/starhub/campaigns', {
    headers: root,
    data: {
      shopId: 1, title: 'E2E 免费拿铁 ' + now, description: 'Playwright 写入测试',
      startAt: new Date(now - 60_000).toISOString(), endAt: new Date(now + 15 * 60_000).toISOString(),
      voucherExpiresAt: new Date(now + 86_400_000).toISOString(), total: 2,
    },
  })
  expect(created.status()).toBe(200)
  const campaign = (await created.json()).data
  expect(campaign.state).toBe('DRAFT')
  const warm = await Promise.all([1, 2, 3].map(() =>
    request.post('http://127.0.0.1:8200/starhub/campaigns/' + campaign.id + '/warmup', { headers: root })))
  for (const r of warm) expect(r.status()).toBe(200)
  const edit = await request.put('http://127.0.0.1:8200/starhub/campaigns/' + campaign.id, {
    headers: root, data: { ...campaign, total: 99, version: 1 },
  })
  expect(edit.status()).toBe(409)

  const other = await token(request, 2)
  expect((await request.get('/api/v1/marketing/campaigns/' + campaign.id, { headers: bearer(other) })).status()).toBe(404)
  const foreign = await request.post('/api/v1/marketing/campaigns/' + campaign.id + '/claims', {
    headers: { ...bearer(other), 'Idempotency-Key': crypto.randomUUID() },
  })
  expect(foreign.status()).toBe(404)

  await signIn(page, 1)
  await page.goto('/#coupons/' + campaign.id)
  await expect(page.getByRole('heading', { name: campaign.title })).toBeVisible()
  const take = page.getByRole('button', { name: '立即领取' })
  await take.dblclick()
  await expect(page.getByText('领取成功，券已到账')).toBeVisible({ timeout: 30_000 })
  const code = (await page.locator('.claim-box .code').textContent())!.trim()
  await page.reload()
  await expect(page.getByText('领取成功，券已到账')).toBeVisible({ timeout: 15_000 })
  // V0.8: lists and results only carry the masked code; the usable code is shown on demand.
  expect(code).toMatch(/^[A-HJ-NP-Z2-9]{2}•{8}[A-HJ-NP-Z2-9]{2}$/)
  await page.getByRole('link', { name: '查看我的优惠券' }).click()
  await expect(page.getByText(code)).toBeVisible()
  const card = page.locator('.voucher', { hasText: code })
  await expect(card.locator('.status')).toHaveText('可用')
  await card.getByRole('button', { name: '出示核销码' }).click()
  await expect(page.getByLabel('核销码', { exact: true })).toHaveText(/^[A-HJ-NP-Z2-9]{4} [A-HJ-NP-Z2-9]{4} [A-HJ-NP-Z2-9]{4}$/)
  await page.getByRole('button', { name: '完成' }).click()

  const me = await token(request, 1)
  const again = await request.post('/api/v1/marketing/campaigns/' + campaign.id + '/claims', {
    headers: { ...bearer(me), 'Idempotency-Key': crypto.randomUUID() },
  })
  expect(again.status()).toBe(409)
  expect((await again.json()).data.reason).toBe('ALREADY_CLAIMED')
  const peer = await token(request, 3)
  const result = (await (await request.get('/api/v1/marketing/campaigns/' + campaign.id, { headers: bearer(me) })).json())
    .data.campaign.mine
  expect((await request.get('/api/v1/marketing/claims/' + result.requestId, { headers: bearer(peer) })).status()).toBe(404)
  const diag = await request.get('http://127.0.0.1:8200/starhub/campaigns/' + campaign.id + '/diagnostics', { headers: root })
  expect((await diag.json()).data.problems).toEqual([])
  for (const t of [other, me, peer]) await request.post('/api/v1/auth/logout', { headers: bearer(t) })
  await signOut(page)
})
