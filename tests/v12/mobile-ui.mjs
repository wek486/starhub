// Drives the built H5 client at 390 px: a student posts a lost-item notice, a classmate comments,
// the owner resolves and archives it; an organizer publishes an event from the form; an attendee
// enrolls and checks in with the 6-digit code. Screenshots go to V12_SHOTS.
import { execFileSync } from 'node:child_process'
import { mkdirSync } from 'node:fs'
import { join } from 'node:path'
import assert from 'node:assert/strict'
import { chromium } from '../../apps/web/node_modules/playwright/index.mjs'

const env = process.env
assert.match(env.DB_USER ?? '', /^shv12[a-f0-9]{16}$/, 'Run through infra/test-v12.ps1')
const shots = env.V12_SHOTS
mkdirSync(shots, { recursive: true })
const base = `http://127.0.0.1:${env.H5_PORT ?? 5186}/`
const sql = (q) => execFileSync('mysql', ['--no-defaults', '--protocol=TCP', '-h127.0.0.1', '-P13306', '-u' + env.DB_USER, env.DB_USER,
  '-N', '-B', '-e', q], { encoding: 'utf8', env: { ...env, MYSQL_PWD: env.DB_PASSWORD } }).trim()

const browser = await chromium.launch({ channel: process.platform === 'win32' ? 'msedge' : undefined })
const device = { viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, isMobile: true, hasTouch: true }
const shot = (page, name) => page.screenshot({ path: join(shots, name + '.png') })
const ok = (label) => console.log('  ✓ ' + label)

async function signIn(username) {
  const context = await browser.newContext(device)
  const page = await context.newPage()
  page.on('pageerror', (e) => { throw e })
  await page.goto(base + '#/pages/login/index')
  await page.locator('[data-test=username] input').fill(username)
  await page.locator('[data-test=password] input').fill(env.STARHUB_STUDENT1)
  await page.locator('[data-test=login]').click()
  await page.locator('[data-test=listing]').first().waitFor({ timeout: 15000 })
  return page
}
const open = (page, path) => page.goto(base + '#/pages/' + path)

// 1. Feed, then a lost-item notice from the form.
const owner = await signIn('v12u300591')
await open(owner, 'community/index')
await owner.locator('[data-test=topic]').first().waitFor()
assert.ok(await owner.locator('[data-test=topic]').count() >= 3, 'feed shows the demo posts')
await shot(owner, 'v12-01-feed')
const title = '丢了一把蓝色雨伞 ' + Date.now().toString().slice(-4)
await owner.locator('[data-test=compose]').click()
await owner.locator('[data-test=kind-LOST]').click()
await owner.locator('[data-test=topic-title] input').fill(title)
await owner.locator('[data-test=topic-place] input').fill('图书馆三楼自习区')
await owner.locator('[data-test=topic-body] textarea').fill('伞柄上贴着星星贴纸，捡到请在评论区说一声')
await shot(owner, 'v12-02-compose')
await owner.locator('[data-test=topic-submit]').click()
await owner.getByText('伞柄上贴着星星贴纸').waitFor()
ok('feed lists campus posts; a 寻物 notice is posted from the form')

// 2. A classmate finds it under the 寻物 tab and comments.
const finder = await signIn('v12u300592')
await open(finder, 'community/index')
await finder.locator('[data-test=tab-LOST]').click()
const card = finder.locator('[data-test=topic]', { hasText: title })
await card.waitFor()
await card.click()
await finder.locator('[data-test=comment-input] input').fill('在三楼服务台看到一把，去问问')
await finder.locator('[data-test=comment-send]').click()
await finder.locator('[data-test=comment]', { hasText: '三楼服务台' }).waitFor()
await shot(finder, 'v12-03-comment')
ok('classmate filters by 寻物, opens it and comments')

// 3. Owner sees the comment, resolves, then archives.
await owner.reload()
await owner.locator('[data-test=comment]', { hasText: '三楼服务台' }).waitFor()
await owner.locator('[data-test=resolve]').click()
await owner.locator('[data-test=resolved]').waitFor()
await shot(owner, 'v12-04-resolved')
await owner.locator('[data-test=archive]').click()
for (let i = 0; i < 20 && sql(`SELECT state FROM community_post WHERE title='${title}'`) !== 'ARCHIVED'; i++) await owner.waitForTimeout(250)
assert.equal(sql(`SELECT state FROM community_post WHERE title='${title}'`), 'ARCHIVED')
ok('owner sees the comment, marks 已解决, then archives (ARCHIVED in DB)')

// 4. Organizer publishes an event from the form and sees the code.
const organizer = owner
const eventTitle = '周末羽毛球约球 ' + Date.now().toString().slice(-4)
await open(organizer, 'community/index')
await organizer.locator('[data-test=tab-EVENTS]').click()
await organizer.locator('[data-test=compose]').click()
await organizer.locator('[data-test=event-title] input').fill(eventTitle)
await organizer.locator('[data-test=event-place] input').fill('体育馆 2 号场')
await organizer.locator('[data-test=event-capacity] input').fill('8')
await organizer.locator('[data-test=event-detail] textarea').fill('自带球拍，新手友好')
const [chooser] = await Promise.all([organizer.waitForEvent('filechooser'), organizer.locator('[data-test=event-cover]').click()])
await chooser.setFiles('docs/screens/web-market.png')
await organizer.locator('[data-test=event-cover-drop]').waitFor()
await shot(organizer, 'v12-05-event-form')
await organizer.locator('[data-test=event-submit]').click()
const code = organizer.locator('[data-test=checkin-code]')
await code.waitFor()
assert.match(await code.innerText(), /^\d{6}$/, 'organizer sees a 6-digit code')
await organizer.locator('[data-test=event-cover] img').waitFor({ state: 'attached' })
await shot(organizer, 'v12-06-event-organizer')
ok('organizer publishes an event from the form and sees the 6-digit check-in code')

// 5. An event starting in 10 minutes: the attendee enrolls and checks in with the code.
const soon = 8900901
sql(`INSERT INTO campus_event(id,campus_id,organizer_id,title,place,detail,starts_at,ends_at,capacity,state,checkin_code,request_id,created_at,updated_at)
  VALUES(${soon},1,300593,'社团招新宣讲','学生活动中心 101','',UTC_TIMESTAMP(3)+INTERVAL 10 MINUTE,UTC_TIMESTAMP(3)+INTERVAL 70 MINUTE,30,'OPEN','731604','ui-soon',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))`)
await open(finder, 'community/index')
await finder.locator('[data-test=tab-EVENTS]').click()
await finder.locator('[data-test=event]', { hasText: eventTitle }).locator('[data-test=event-cover] img').waitFor({ state: 'attached' })
await shot(finder, 'v12-07-events')
await open(finder, 'event/index?id=' + soon)
await finder.locator('[data-test=enroll]').click()
await finder.locator('[data-test=my-state]', { hasText: '已报名' }).waitFor()
assert.equal(await finder.locator('[data-test=enrolled]').innerText(), '1')
await finder.locator('[data-test=code-input] input').fill('000000')
await finder.locator('[data-test=checkin]').click()
await finder.waitForTimeout(800)
assert.equal(sql(`SELECT COUNT(*) FROM event_enrollment WHERE event_id=${soon} AND checked_in_at IS NOT NULL`), '0', 'wrong code rejected')
await finder.locator('[data-test=code-input] input').fill('731604')
await finder.locator('[data-test=checkin]').click()
await finder.locator('[data-test=my-state]', { hasText: '已签到' }).waitFor()
await shot(finder, 'v12-08-checked-in')
assert.equal(sql(`SELECT COUNT(*) FROM event_enrollment WHERE event_id=${soon} AND checked_in_at IS NOT NULL`), '1')
ok('attendee enrolls, a wrong code is refused, the right code checks in (1 row in DB)')
await browser.close()
