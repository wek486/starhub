import { test, expect, type APIRequestContext } from '@playwright/test'
import { readFileSync } from 'node:fs'

// V0.6 checks against the running demo stack (default sample data, student1 = 湖畔校区).
const key = (id: number) =>
  readFileSync('../../.local/student' + id + '.key', 'utf8').trim()
const headers = { 'X-StarHub-Client': 'web' }
async function token(request: APIRequestContext, id: number) {
  const r = await request.post('/api/v1/auth/login', {
    headers,
    data: { username: 'student' + id, password: key(id), campusId: id === 2 ? 2 : 1, device: 'V0.6 测试' },
  })
  expect(r.status()).toBe(200)
  return (await r.json()).data.accessToken as string
}
const bearer = (t: string) => ({ ...headers, Authorization: 'Bearer ' + t })

test('服务端筛选、全局排序、游标翻页与校区隔离', async ({ request }) => {
  const one = await token(request, 1),
    two = await token(request, 2)
  const get = async (query: string, t = one) => {
    const r = await request.get('/api/v1/search/listings?' + query, { headers: bearer(t) })
    return { status: r.status(), data: (await r.json()).data }
  }
  const sorted = await get('sort=price_asc&size=50')
  const prices = sorted.data.items.map((i: { priceCent: number }) => i.priceCent)
  expect(prices).toEqual([...prices].sort((a, b) => a - b))
  expect(sorted.data.items.every((i: { campusId: string }) => i.campusId === '1')).toBe(true)
  const books = await get('categoryId=2&sort=latest')
  expect(books.data.items.length).toBeGreaterThan(0)
  expect(books.data.items.every((i: { categoryName: string }) => i.categoryName === '书籍')).toBe(true)
  const ranged = await get('minPriceCent=4000&maxPriceCent=7000&sort=price_desc')
  expect(ranged.data.items.every((i: { priceCent: number }) => i.priceCent >= 4000 && i.priceCent <= 7000)).toBe(true)
  // Cursor paging: no duplicates, ends with nextCursor = null.
  const seen: string[] = []
  let cursor = ''
  do {
    const page = await get('sort=latest&size=3' + (cursor ? '&cursor=' + encodeURIComponent(cursor) : ''))
    expect(page.status).toBe(200)
    seen.push(...page.data.items.map((i: { id: string }) => i.id))
    cursor = page.data.nextCursor ?? ''
  } while (cursor && seen.length < 500)
  expect(new Set(seen).size).toBe(seen.length)
  expect(seen).toContain('101')
  expect(seen).not.toContain('201')
  // A cursor is bound to campus and query.
  const first = await get('sort=latest&size=2')
  const c = encodeURIComponent(first.data.nextCursor)
  expect((await get('sort=latest&size=2&cursor=' + c, two)).status).toBe(400)
  expect((await get('q=耳机&sort=latest&size=2&cursor=' + c)).status).toBe(400)
  expect((await get('sort=latest&size=2&cursor=' + c.slice(0, -3) + 'AAA')).status).toBe(400)
  expect((await get('size=51')).status).toBe(400)
  expect((await get('minPriceCent=9&maxPriceCent=1')).status).toBe(400)
  // Highlight is plain text segments.
  const hit = await get('q=' + encodeURIComponent('耳机'))
  const title = hit.data.items.find((i: { id: string }) => i.id === '101').highlight.title
  expect(title.map((s: { text: string }) => s.text).join('')).toBe('银色头戴式降噪耳机')
  expect(title).toContainEqual({ text: '耳机', hit: true })
  const suggest = await request.get('/api/v1/search/suggest?q=' + encodeURIComponent('耳'), { headers: bearer(one) })
  const items = (await suggest.json()).data.items
  expect(items.length).toBeGreaterThan(0)
  expect(items.length).toBeLessThanOrEqual(8)
  const elsewhere = await request.get('/api/v1/search/suggest?q=' + encodeURIComponent('教材'), { headers: bearer(one) })
  expect((await elsewhere.json()).data.items.map((s: { id: string }) => s.id)).not.toContain('201')
  for (const t of [one, two]) await request.post('/api/v1/auth/logout', { headers: bearer(t) })
})

test('营销服务经网关：公开健康检查，业务接口需要登录', async ({ request }) => {
  const health = await request.get('/api/v1/marketing/health')
  expect(health.status()).toBe(200)
  expect((await health.json()).data).toEqual({ service: 'starhub-marketing', status: 'UP' })
  const forged = await request.get('/api/v1/marketing/campaigns', { headers: { 'X-User-Id': '1', 'X-Demo-User': '1' } })
  expect(forged.status()).toBe(401)
  const t = await token(request, 1)
  const mine = await request.get('/api/v1/marketing/campaigns', { headers: { ...bearer(t), 'X-User-Id': '3' } })
  expect(mine.status()).toBe(200)
  expect((await mine.json()).data.viewerId).toBe('1')
  await request.post('/api/v1/auth/logout', { headers: bearer(t) })
  expect((await request.get('/api/v1/marketing/campaigns', { headers: bearer(t) })).status()).toBe(401)
})

for (const width of [1360, 390]) {
  test('加载更多、高亮、联想与返回列表 ' + width, async ({ page }) => {
    await page.setViewportSize({ width, height: 900 })
    // Smaller pages make "加载更多" reachable with the eight sample items.
    await page.route('**/api/v1/search/listings?*', (route) => {
      const url = new URL(route.request().url())
      url.searchParams.set('size', '3')
      route.continue({ url: url.toString() })
    })
    await page.goto('/')
    await page.getByLabel('所在校区').selectOption('1')
    await page.getByLabel('学生账号').fill('student1')
    await page.getByLabel('密码').fill(key(1))
    await page.getByRole('button', { name: '登录', exact: true }).click()
    const cards = page.locator('.grid article')
    await expect(cards.first()).toBeVisible()
    // Pages of 3 arrive by button or automatically when the end of the list is near.
    const more = page.getByRole('button', { name: '加载更多' })
    for (let n = 0; n < 20 && !(await page.getByText('已经到底了').isVisible()); n++) {
      if (await more.isVisible()) await more.click().catch(() => {})
      await page.waitForTimeout(200)
    }
    await expect(page.getByText('已经到底了')).toBeVisible()
    const all = await cards.count()
    expect(all).toBeGreaterThan(3)
    const ids = await cards.locator('a').evaluateAll((as) => as.map((a) => a.getAttribute('href')))
    expect(new Set(ids).size).toBe(all)
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width)
    await cards.last().locator('a').click()
    await expect(page.locator('.detail')).toBeVisible()
    await page.getByText('返回市集').click()
    await expect(cards).toHaveCount(all)
    await page.getByLabel('搜索本校闲置').fill('耳机')
    await expect(page.locator('.grid h2 mark').first()).toHaveText('耳机')
    await expect.poll(() => page.locator('#suggestions option').count()).toBeGreaterThan(0)
    await page.getByLabel('排序').selectOption('price_desc')
    await expect(cards.first()).toBeVisible()
    await page.getByRole('button', { name: '登录设备' }).click()
    await page.getByText('退出当前设备').click()
  })
}
