import {
  test,
  expect,
  type Page,
  type APIRequestContext,
} from '@playwright/test'
import { readFileSync } from 'node:fs'

const key = (id: number) =>
  readFileSync('../../.local/student' + id + '.key', 'utf8').trim()
const headers = { 'X-StarHub-Client': 'web' }
const bearer = (token: string) => ({
  ...headers,
  Authorization: 'Bearer ' + token,
})
async function login(request: APIRequestContext, id: number, device = '测试') {
  const response = await request.post('/api/v1/auth/login', {
    headers,
    data: { username: 'student' + id, password: key(id), campusId: id, device },
  })
  expect(response.status()).toBe(200)
  return (await response.json()).data.accessToken as string
}
async function signIn(page: Page, id: number) {
  await page.getByLabel('所在校区').selectOption(String(id))
  await page.getByLabel('学生账号').fill('student' + id)
  await page.getByLabel('密码').fill(key(id))
  await page.getByRole('button', { name: '登录', exact: true }).click()
}
async function signOut(page: Page) {
  await page.getByRole('button', { name: '登录设备' }).click()
  await page.getByText('退出当前设备').click()
  await expect(page.getByLabel('学生账号')).toBeVisible()
}

test('Core、Gateway、Vite 同一条请求链', async ({ request }) => {
  for (const port of [8100, 8080, 5173]) {
    const r = await request.get('http://127.0.0.1:' + port + '/api/v1/ping')
    expect(await r.json()).toMatchObject({
      code: 200,
      data: 'pong',
      requestId: expect.any(String),
    })
  }
})
test('网关转发买卖订单并校验身份', async ({ request }) => {
  const path = '/api/v1/me/orders'
  expect((await request.get(path)).status()).toBe(401)
  const headers = bearer(await login(request, 1))
  for (const side of ['buyer', 'seller']) {
    const response = await request.get(path + '?side=' + side, { headers })
    expect(response.status()).toBe(200)
    const orders = (await response.json()).data
    expect(Array.isArray(orders)).toBe(true)
    for (const order of orders) expect(order[side + 'Id']).toBe('1')
  }
})

test('分页、校区隔离与在售状态', async ({ request }) => {
  const url = '/api/v1/listings'
  const one = await login(request, 1),
    two = await login(request, 2)
  const page = await (
    await request.get(url + '?size=2&page=2', { headers: bearer(one) })
  ).json()
  expect(page.data.total).toBeGreaterThanOrEqual(8)
  expect(page.data.items).toHaveLength(2)
  const first = await (
    await request.get(url + '?size=2&page=1', { headers: bearer(one) })
  ).json()
  expect(
    new Set([...first.data.items, ...page.data.items].map((i) => i.id)).size,
  ).toBe(4)
  for (const [path, user, status] of [
    ['/101', '2', 404],
    ['/201', '1', 404],
    ['/201', '2', 200],
    ['/109', '1', 404],
    ['/110', '1', 404],
    ['?size=51', '1', 400],
    ['?page=0', '1', 400],
    ['', '9', 401],
  ] as const) {
    const r = await request.get(url + path, {
      headers: {
        ...(user === '9' ? {} : bearer(user === '1' ? one : two)),
        'X-Demo-User': '2',
      },
    })
    expect(r.status(), path).toBe(status)
    expect((await r.json()).code).toBe(status)
  }
  for (const token of [one, two])
    await request.post('/api/v1/auth/logout', { headers: bearer(token) })
})
for (const width of [1360, 390]) {
  test('浏览、收藏、详情刷新、切换校区 ' + width, async ({ page }) => {
    await page.setViewportSize({ width, height: 900 })
    await page.goto('/')
    await expect(page.getByLabel('学生账号')).toBeVisible()
    await page.screenshot({ path: '../../.local/login-' + width + '.png' })
    await signIn(page, 1)
    const items = page.locator('.grid article')
    await expect(items.filter({ hasText: '银色头戴式降噪耳机' })).toBeVisible()
    expect(
      await page.evaluate(() => document.documentElement.scrollWidth),
    ).toBeLessThanOrEqual(width)
    await page.screenshot({ path: '../../.local/view-' + width + '.png' })
    await page.getByText('书籍', { exact: true }).first().click()
    await expect(items.filter({ hasText: '设计与色彩入门三册' })).toBeVisible()
    await expect(items.filter({ hasText: '银色头戴式降噪耳机' })).toHaveCount(0)
    await page.getByRole('button', { name: '全部' }).click()
    await page.getByRole('searchbox').fill('耳机')
    await expect(items.filter({ hasText: '设计与色彩入门三册' })).toHaveCount(0)
    await page.locator('a[href="#101"]').click()
    await page.reload()
    await expect(page.locator('.detail')).toContainText('图书馆')
    await page.getByText('收藏商品').click()
    await page.getByText('返回市集').click()
    await expect(page.locator('.saved')).toContainText('1')
    await signOut(page)
    await signIn(page, 2)
    await expect(page.locator('a[href="#201"]')).toBeVisible()
    await expect(page.locator('.saved')).toContainText('0')
    await page.goto('/#101')
    await expect(page.getByRole('alert')).toContainText('不属于当前校区')
    await signOut(page)
  })
}
test('断网后可以重试', async ({ page }) => {
  // V0.6: the market list comes from the search endpoint.
  await page.route('**/api/v1/search/listings*', (route) => route.abort())
  await page.goto('/')
  await signIn(page, 1)
  await expect(page.getByRole('alert')).toBeVisible()
  await page.unrouteAll()
  await page.getByText('重试').click()
  await expect(page.locator('a[href="#101"]')).toBeVisible()
  await signOut(page)
})

test('从设备面板退出另一个浏览器，保留当前登录', async ({ browser, page }) => {
  const other = await browser.newContext({
    baseURL: 'http://127.0.0.1:5173',
    userAgent: 'StarHub Mobile',
  })
  try {
    const phone = await other.newPage()
    await page.goto('/')
    await signIn(page, 1)
    await phone.goto('/')
    await signIn(phone, 1)
    await expect(phone.locator('a[href="#101"]')).toBeVisible()
    await page.getByRole('button', { name: '登录设备' }).click()
    const row = page.locator('.device').filter({ hasText: '手机' }).first()
    await row.getByText('移除').click()
    await expect(page.getByText('退出当前设备')).toBeEnabled()
    await phone.reload()
    await expect(phone.getByLabel('学生账号')).toBeVisible()
    await page.reload()
    await expect(page.locator('a[href="#101"]')).toBeVisible()
    await signOut(page)
  } finally {
    await other.close()
  }
})
