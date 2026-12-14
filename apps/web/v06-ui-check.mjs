// Lives next to order-check.mjs so it can import @playwright/test from apps/web.
// Browser check of the V0.6 market page against the isolated 10k dataset (Edge on Windows).
// The page is served by the normal Vite dev server on 5173; every /api/v1 call is routed to a test Core.
import { chromium, expect } from '@playwright/test'
import assert from 'node:assert/strict'
import { PORTS, env, sql } from '../../tests/v06/lib.mjs'

const browser = await chromium.launch({ channel: process.platform === 'win32' ? 'msedge' : undefined })
const pass = (line) => console.log('PASS ui ' + line)

async function open(width, core = PORTS.coreA) {
  const page = await browser.newPage({ viewport: { width, height: 900 },
    ...(width === 390 ? { userAgent: 'StarHub Mobile' } : {}) })
  page.setDefaultTimeout(10000)
  await page.route('**/api/v1/**', async (route) => {
    const u = new URL(route.request().url())
    await route.fulfill({ response: await route.fetch({ url: core + u.pathname + u.search }) })
  })
  await page.goto('http://127.0.0.1:5173/')
  await page.getByLabel('学生账号').fill('student1')
  await page.getByLabel('密码').fill(env.STARHUB_STUDENT1)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await page.locator('.grid article').first().waitFor()
  return page
}
const cards = (page) => page.locator('.grid article')
const fits = (page) => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)

try {
  const page = await open(1360)
  const visible = Number(sql("SELECT COUNT(*) FROM listing WHERE campus_id=1 AND status='ON_SALE'"))
  await expect(page.locator('h1 small')).toHaveText('约 ' + visible + ' 件闲置')
  await expect(cards(page)).toHaveCount(20)
  await page.getByRole('button', { name: '加载更多' }).click()
  await expect.poll(() => cards(page).count()).toBeGreaterThanOrEqual(40)
  const hrefs = () => cards(page).locator('a').evaluateAll((as) => as.map((a) => a.getAttribute('href')))
  const loaded = await hrefs()
  assert.equal(new Set(loaded).size, loaded.length, 'no duplicate cards after loading more')
  pass('total from server, incremental load without duplicates')

  // Detail and back keeps the loaded list (no reset) and the scroll position.
  const target = cards(page).nth(25)
  await target.scrollIntoViewIfNeeded()
  const before = await page.evaluate(() => scrollY)
  const kept = await hrefs()
  const href = await target.locator('a').getAttribute('href')
  await target.locator('a').click()
  await expect(page.locator('.detail')).toBeVisible()
  await page.getByText('返回市集').click()
  await expect(page.locator(`a[href="${href}"]`)).toBeInViewport()
  assert.deepEqual((await hrefs()).slice(0, kept.length), kept, 'list kept, not reloaded')
  assert.ok(Math.abs((await page.evaluate(() => scrollY)) - before) < 120, 'scroll restored')
  pass('detail → back keeps the loaded list and scroll position')

  // Markup in data is shown as text and highlighted with <mark>.
  await page.getByLabel('搜索本校闲置').fill('<b>')
  const markup = cards(page).filter({ hasText: '<b>加粗</b> 宿舍台灯' })
  await expect(markup).toBeVisible()
  await expect(markup.locator('h2 b')).toHaveCount(0)
  await expect(markup.locator('h2 mark').first()).toHaveText('<b>')
  pass('untrusted markup rendered as text with highlight')

  // Suggestions: debounced, campus filtered, at most 8.
  await page.getByLabel('搜索本校闲置').fill('耳')
  await expect.poll(() => page.locator('#suggestions option').count()).toBeGreaterThan(0)
  assert.ok((await page.locator('#suggestions option').count()) <= 8)
  const titles = await page.locator('#suggestions option').evaluateAll((os) => os.map((o) => o.value))
  assert.ok(titles.every((t) => t.includes('耳')) && !titles.includes('降噪耳机 松林专属'))
  pass('suggestions ≤ 8, same campus only')

  // Server-side category, price range and price sort.
  await page.getByLabel('搜索本校闲置').fill('')
  await page.getByRole('button', { name: '书籍', exact: true }).click()
  await page.getByLabel('最低价（元）').fill('50')
  await page.getByLabel('最高价（元）').fill('300')
  await page.getByLabel('排序').selectOption('price_asc')
  const expectedFirst = sql("SELECT title FROM listing WHERE campus_id=1 AND status='ON_SALE' AND category_id=2 AND price_cent BETWEEN 5000 AND 30000 ORDER BY price_cent, id LIMIT 1")
  await expect(cards(page).first().locator('h2')).toHaveText(expectedFirst)
  const prices = await cards(page).locator('strong').allTextContents()
  const values = prices.map((p) => Number(p.replace(/[^\d.]/g, '')))
  assert.ok(values.every((v, i) => v >= 50 && v <= 300 && (i === 0 || v >= values[i - 1])), 'sorted within range')
  await page.getByLabel('最低价（元）').fill('400')
  await expect(page.getByRole('alert')).toHaveText('最低价不能高于最高价')
  pass('category, price range and global price sort come from the server')

  // Expired cursor shows a re-search prompt.
  await page.getByLabel('最低价（元）').fill('')
  await page.getByLabel('最高价（元）').fill('')
  await page.getByRole('button', { name: '全部', exact: true }).click()
  await expect(cards(page)).toHaveCount(20)
  const paging = (url) => url.pathname.endsWith('/search/listings') && url.searchParams.has('cursor')
  await page.route(paging, (route) =>
    route.fulfill({ status: 410, contentType: 'application/json',
      body: JSON.stringify({ code: 410, message: '搜索结果已过期，请重新搜索', requestId: 't' }) }))
  await page.getByRole('button', { name: '加载更多' }).click()
  await expect(page.getByRole('alert')).toContainText('搜索结果已过期')
  await page.unroute(paging)
  await page.getByRole('button', { name: '重新搜索' }).click()
  await expect(cards(page)).toHaveCount(20)
  pass('expired cursor → prompt → new search')
  await page.screenshot({ path: '.local/v06-desktop.png' })

  // Mobile layout with filters and highlights.
  const phone = await open(390)
  await phone.getByLabel('搜索本校闲置').fill('降噪耳机')
  await expect(phone.locator('.grid mark').first()).toBeVisible()
  assert.ok(await fits(phone), 'no horizontal scroll at 390px')
  await phone.screenshot({ path: '.local/v06-mobile.png', fullPage: false })
  pass('390px layout fits with highlights')

  await page.getByRole('button', { name: '登录设备' }).click()
  await page.locator('.device').filter({ hasText: '手机' }).getByText('移除').click()
  await expect(page.locator('.device').filter({ hasText: '手机' })).toHaveCount(0)
  await phone.reload()
  await expect(phone.getByLabel('学生账号')).toBeVisible()
  await page.reload()
  await expect(page.getByRole('button', { name: '登录设备' })).toBeVisible()
  pass('revoking the other device keeps the current session')

  // Search down: banner and MySQL results.
  const degraded = await open(1280, PORTS.coreC)
  await expect(degraded.getByText('搜索服务暂不可用')).toBeVisible()
  await expect(cards(degraded).first()).toBeVisible()
  pass('degraded banner when search is unavailable')
} finally {
  await browser.close()
}
console.log('V0.6 UI check passed.')
