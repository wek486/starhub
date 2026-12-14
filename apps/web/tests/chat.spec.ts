import { test, expect, type Browser, type Page, type APIRequestContext, request as playwrightRequest } from '@playwright/test'
import { mkdirSync } from 'node:fs'

// V0.9 chat in real browsers against the isolated stack of infra/test-v09.ps1 (STARHUB_V09_LIVE=1).
// Passwords are the run's random STARHUB_STUDENT<n> values; v09u* test users share student1's.
// Seeding goes straight to IM instance a (STARHUB_V09_IM) so the gateway's send limit does not slow it.
const live = process.env.STARHUB_V09_LIVE === '1'
const imUrl = process.env.STARHUB_V09_IM ?? 'http://127.0.0.1:8141'
const coreUrl = process.env.STARHUB_V09_CORE ?? 'http://127.0.0.1:8116'
const shots = process.env.STARHUB_V09_SHOTS ?? '../../.local/v09-screens'
const PRIVATE = 'V09PRIVATE'
const desktop = { width: 1280, height: 860 }
const phone = { width: 390, height: 844 }
const password = (n: number) => process.env['STARHUB_STUDENT' + n] ?? ''

test.skip(!live, 'needs the isolated V0.9 stack (infra/test-v09.ps1)')
test.describe.configure({ mode: 'serial' })
mkdirSync(shots, { recursive: true })

async function signIn(browser: Browser, username: string, pass: string, viewport = desktop) {
  const context = await browser.newContext({ viewport })
  const page = await context.newPage()
  await page.goto('/')
  await page.getByLabel('所在校区').selectOption('1')
  await page.getByLabel('学生账号').fill(username)
  await page.getByLabel('密码').fill(pass)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByTestId('inbox-link')).toBeVisible()
  return page
}

type Api = { ctx: APIRequestContext; token: string; user: string }
async function apiLogin(username: string, pass: string): Promise<Api> {
  const ctx = await playwrightRequest.newContext({ extraHTTPHeaders: { 'X-StarHub-Client': 'web' } })
  const r = await ctx.post(coreUrl + '/api/v1/auth/login', { data: { username, password: pass, campusId: 1, device: 'v09-seed' } })
  expect(r.status()).toBe(200)
  const data = (await r.json()).data
  return { ctx, token: data.accessToken, user: data.user.id }
}
async function post(api: Api, path: string, data: unknown) {
  const r = await api.ctx.post(imUrl + path, { data, headers: { Authorization: 'Bearer ' + api.token } })
  expect(r.status(), path + ' ' + (await r.text())).toBe(200)
  return (await r.json()).data
}
const say = (api: Api, c: string, text: string) =>
  post(api, `/api/v1/conversations/${c}/messages`, { clientMsgId: crypto.randomUUID().replaceAll('-', ''), type: 'TEXT', body: text })

async function noHorizontalScroll(page: Page) {
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1)).toBe(true)
}

test('两个浏览器实时聊天：联系卖家、未读角标、已读回执、商品卡片、断网失败重试、HTML 不执行', async ({ browser }) => {
  test.setTimeout(180_000)
  const buyer = await signIn(browser, 'v09u100011', password(1))
  const seller = await signIn(browser, 'student3', password(3))

  // Buyer: listing detail -> 联系卖家 -> the conversation opens.
  await buyer.goto('/#106')
  await buyer.getByRole('button', { name: '联系卖家' }).click()
  await expect(buyer).toHaveURL(/#messages\/\d+$/)
  const c = buyer.url().split('/').pop()!
  await expect(buyer.locator('.chat-peer b')).toHaveText('student3')
  await expect(buyer.getByText('还没有消息，说点什么吧')).toBeVisible()
  // Clicking again lands on the same conversation.
  await buyer.goto('/#106')
  await buyer.getByRole('button', { name: '联系卖家' }).click()
  await expect(buyer).toHaveURL(new RegExp('#messages/' + c + '$'))

  const hostile = `${PRIVATE} <img src=x onerror="window.__xss=1"><b>粗体</b>`
  await buyer.getByLabel('输入消息').fill(hostile)
  await buyer.getByLabel('输入消息').press('Enter')
  await expect(buyer.locator('.bubble-row.mine .bubble').last()).toHaveText(hostile)
  await expect(buyer.locator('.bubble-row.mine .meta-line').last()).toContainText(/已发送|已送达|已读/)

  // Seller: badge, list, open, sees the text as text, replies.
  await expect(seller.getByTestId('unread-badge')).toBeVisible()
  await seller.getByTestId('inbox-link').click()
  const row = seller.locator(`[data-conversation="${c}"]`)
  await expect(row).toContainText('v09u100011')
  await expect(row.locator('.dot')).toHaveText('1')
  await row.click()
  await expect(seller.locator('.bubble').last()).toHaveText(hostile)
  expect(await seller.locator('.chat-scroll .bubble:not(.card) img, .chat-scroll .bubble:not(.card) b').count()).toBe(0)
  expect(await seller.evaluate(() => (window as unknown as { __xss?: number }).__xss)).toBeUndefined()
  await expect(row.locator('.dot')).toHaveCount(0)
  await expect(buyer.locator('.bubble-row.mine .meta-line').last()).toContainText('已读')
  await seller.getByLabel('输入消息').fill(PRIVATE + ' 你好，还在的')
  await seller.getByRole('button', { name: '发送', exact: true }).click()
  await expect(buyer.locator('.bubble-row:not(.mine) .bubble').last()).toHaveText(PRIVATE + ' 你好，还在的')

  // Product card: snapshot from the server, click re-checks the listing.
  await buyer.getByRole('button', { name: '发送商品卡片' }).click()
  const card = seller.locator('.bubble.card').last()
  await expect(card).toContainText('发送时价格')
  await expect(buyer.locator('.bubble.card').last()).toBeVisible()
  await card.click()
  await expect(seller).toHaveURL(/#106$/)
  await expect(seller.getByRole('heading', { level: 1 })).toBeVisible()
  await seller.goBack()
  await expect(seller.locator('.chat')).toBeVisible()

  // Desktop screenshots of both sides.
  await buyer.screenshot({ path: `${shots}/desktop-buyer-chat.png` })
  await seller.screenshot({ path: `${shots}/desktop-seller-chat.png` })

  // Network down: the send fails visibly, the banner shows, retry after recovery stores it once.
  await buyer.context().setOffline(true)
  const lost = `${PRIVATE} 断网时发送 ${Date.now()}`
  await buyer.getByLabel('输入消息').fill(lost)
  await buyer.getByLabel('输入消息').press('Enter')
  await expect(buyer.locator('.bubble-row.failed')).toBeVisible({ timeout: 20_000 })
  await expect(buyer.locator('.chat-offline')).toBeVisible({ timeout: 30_000 })
  await buyer.screenshot({ path: `${shots}/desktop-buyer-offline-failed.png` })
  await buyer.context().setOffline(false)
  await buyer.locator('.bubble-row.failed').getByRole('button', { name: '重试' }).click()
  await expect(buyer.locator('.bubble-row.failed')).toHaveCount(0)
  await expect(buyer.locator('.chat-offline')).toHaveCount(0, { timeout: 40_000 })
  await expect(seller.locator('.bubble', { hasText: lost })).toHaveCount(1)

  // Unread badge on the buyer side while it is on the market page.
  await buyer.goto('/#')
  await seller.getByLabel('输入消息').fill(PRIVATE + ' 一')
  await seller.getByLabel('输入消息').press('Enter')
  await seller.getByLabel('输入消息').fill(PRIVATE + ' 二')
  await seller.getByLabel('输入消息').press('Enter')
  await expect(buyer.getByTestId('unread-badge')).toHaveText('2')
  await buyer.screenshot({ path: `${shots}/desktop-buyer-badge.png` })
  await buyer.getByTestId('inbox-link').click()
  await buyer.locator(`[data-conversation="${c}"]`).click()
  await expect(buyer.locator('.bubble').last()).toHaveText(PRIVATE + ' 二')
  await expect(buyer.getByTestId('unread-badge')).toHaveCount(0)
  await buyer.context().close()
  await seller.context().close()
})

test('历史消息向上加载保持阅读位置；阅读旧消息时新消息不强制滚动', async ({ browser }) => {
  test.setTimeout(150_000)
  const buyerApi = await apiLogin('v09u100012', password(1))
  const sellerApi = await apiLogin('student3', password(3))
  const c = (await post(buyerApi, '/api/v1/conversations', { listingId: '107' })).id as string
  for (let i = 1; i <= 80; i++) await say(sellerApi, c, `${PRIVATE} 历史 #${String(i).padStart(2, '0')}`)

  const page = await signIn(browser, 'v09u100012', password(1))
  await page.goto('/#messages/' + c)
  await expect(page.locator('.bubble').last()).toHaveText(`${PRIVATE} 历史 #80`)
  const scroller = page.locator('.chat-scroll')
  // Latest page (30) shown at the bottom.
  expect(await scroller.evaluate((el) => el.scrollHeight - el.scrollTop - el.clientHeight)).toBeLessThan(5)
  const firstSeq = Number(await page.locator('.bubble-row').first().getAttribute('data-seq'))
  expect(firstSeq).toBe(51)
  const offset = () =>
    page.evaluate((seq) => {
      const box = document.querySelector('.chat-scroll')!.getBoundingClientRect()
      return document.querySelector(`[data-seq="${seq}"]`)!.getBoundingClientRect().top - box.top
    }, firstSeq)
  // Measured in the same task as the scroll, before the scroll event loads anything.
  const before = await page.evaluate((seq) => {
    const scroll = document.querySelector('.chat-scroll')!
    scroll.scrollTop = 0
    return document.querySelector(`[data-seq="${seq}"]`)!.getBoundingClientRect().top - scroll.getBoundingClientRect().top
  }, firstSeq)
  await expect(page.locator('[data-seq="21"]')).toHaveCount(1)
  // The message that was at the top stays where the reader saw it.
  expect(Math.abs((await offset()) - before)).toBeLessThan(40)
  await page.screenshot({ path: `${shots}/desktop-history.png` })
  // Load everything, then read old messages in the middle.
  await scroller.evaluate((el) => (el.scrollTop = 0))
  await expect(page.locator('[data-seq="1"]')).toHaveCount(1)
  await expect(page.getByText('没有更早的消息了')).toBeVisible()
  await page.locator('[data-seq="10"]').scrollIntoViewIfNeeded()
  const reading = await scroller.evaluate((el) => el.scrollTop)
  await say(sellerApi, c, `${PRIVATE} 阅读旧消息时到达`)
  await expect(page.locator('.chat-fresh')).toHaveText(/1 条新消息/)
  expect(Math.abs((await scroller.evaluate((el) => el.scrollTop)) - reading)).toBeLessThan(3)
  await page.screenshot({ path: `${shots}/desktop-new-message-pill.png` })
  await page.locator('.chat-fresh').click()
  await expect(page.locator('.bubble').last()).toBeInViewport()
  await page.context().close()
  await buyerApi.ctx.dispose()
  await sellerApi.ctx.dispose()
})

test('390px 手机：会话列表与全屏聊天、无横向滚动', async ({ browser }) => {
  test.setTimeout(90_000)
  const page = await signIn(browser, 'v09u100012', password(1), phone)
  await noHorizontalScroll(page)
  await page.screenshot({ path: `${shots}/mobile-market-badge.png` })
  await page.getByTestId('inbox-link').click()
  await expect(page.locator('.inbox-list li').first()).toBeVisible()
  await expect(page.locator('.chat-pane')).toBeHidden()
  await noHorizontalScroll(page)
  await page.screenshot({ path: `${shots}/mobile-list.png` })
  await page.locator('.inbox-list li a').first().click()
  await expect(page.locator('.chat')).toBeVisible()
  await expect(page.locator('.chat-back')).toBeVisible()
  await page.getByLabel('输入消息').fill(PRIVATE + ' 手机发送')
  await page.getByRole('button', { name: '发送', exact: true }).click()
  await expect(page.locator('.bubble-row.mine .bubble').last()).toHaveText(PRIVATE + ' 手机发送')
  await noHorizontalScroll(page)
  await page.screenshot({ path: `${shots}/mobile-chat.png` })
  await page.locator('.chat-back').click()
  await expect(page.locator('.inbox-list')).toBeVisible()
  await page.goto('/#106')
  await expect(page.getByRole('button', { name: '联系卖家' })).toBeVisible()
  await noHorizontalScroll(page)
  await page.screenshot({ path: `${shots}/mobile-detail-contact.png` })
  await page.context().close()
})

test('切换账号清空聊天状态；被移除的设备退出登录', async ({ browser }) => {
  test.setTimeout(90_000)
  const page = await signIn(browser, 'v09u100011', password(1))
  await page.getByTestId('inbox-link').click()
  await expect(page.locator('.inbox-list li')).not.toHaveCount(0)
  // Sign out and in as another student in the same tab.
  await page.getByRole('button', { name: '登录设备' }).click()
  await page.getByRole('button', { name: '退出当前设备' }).click()
  await expect(page.getByRole('heading', { name: '登录校园市集' })).toBeVisible()
  await page.getByLabel('学生账号').fill('v09u100013')
  await page.getByLabel('密码').fill(password(1))
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await page.getByTestId('inbox-link').click()
  await expect(page.getByText('还没有会话')).toBeVisible()
  await expect(page.getByTestId('unread-badge')).toHaveCount(0)
  await expect(page.locator('.inbox-list li')).toHaveCount(0)

  // Another device of the same student removes this one: the open chat page signs out.
  const other = await apiLogin('v09u100013', password(1))
  const sessions = await other.ctx.get(coreUrl + '/api/v1/me/sessions', { headers: { Authorization: 'Bearer ' + other.token } })
  const victim = (await sessions.json()).data.find((d: { current: boolean; name: string }) => !d.current && d.name !== 'v09-seed')
  expect(victim).toBeTruthy()
  const removed = await other.ctx.delete(coreUrl + '/api/v1/me/sessions/' + victim.sid, { headers: { Authorization: 'Bearer ' + other.token } })
  expect(removed.status()).toBe(200)
  await expect(page.getByRole('heading', { name: '登录校园市集' })).toBeVisible({ timeout: 20_000 })
  await page.context().close()
  await other.ctx.dispose()
})
