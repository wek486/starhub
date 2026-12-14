import { chromium, expect } from '@playwright/test'
import { execFileSync } from 'node:child_process'
import assert from 'node:assert/strict'
const env = process.env
assert.match(env.DB_USER, /^shtrade[a-f0-9]{16}$/)
const sql = (query) =>
  execFileSync(
    'mysql',
    [
      '--no-defaults',
      '--protocol=TCP',
      '-h127.0.0.1',
      '-P13306',
      '-u' + env.DB_USER,
      env.DB_USER,
      '-N',
      '-B',
      '-e',
      query,
    ],
    { encoding: 'utf8', env: { ...env, MYSQL_PWD: env.DB_PASSWORD } },
  ).trim()
const core = 'http://127.0.0.1:8110'
async function request(path, token, data, key) {
  const headers = {
    'X-StarHub-Client': 'web',
    'Content-Type': 'application/json',
  }
  if (token) headers.Authorization = 'Bearer ' + token
  if (key) headers['Idempotency-Key'] = key
  const result = await fetch(core + '/api/v1' + path, {
    method: path.endsWith('/price') ? 'PATCH' : data ? 'POST' : 'GET',
    headers,
    body: JSON.stringify(data),
  })
  return { status: result.status, data: (await result.json()).data }
}
async function login(n) {
  const r = await request('/auth/login', null, {
    username: n > 3 ? 'load' + n : 'student' + n,
    password: env['STARHUB_STUDENT' + (n > 3 ? 1 : n)],
    campusId: n === 2 ? 2 : 1,
    device: 'test',
  })
  assert.equal(r.status, 200)
  return r.data.accessToken
}
const reserve = (token, listingId, key = crypto.randomUUID()) =>
  request('/orders', token, { listingId, expectedVersion: 1 }, key)
const [buyer, other, seller] = await Promise.all([1, 2, 3].map(login))
const search = (token, q) => request('/search/listings?q=' + encodeURIComponent(q), token)
const asyncMode = env.STARHUB_OUTBOX_ENABLED === 'True'
const found = (await search(buyer, '耳机')).data
assert.equal(found.degraded, !asyncMode)
assert.deepEqual(found.items.map(x => x.id), ['101'])
assert.equal((await search(other, '耳机')).data.items.length, 0)
assert.equal((await reserve(other, 102)).status, 409)
assert.equal((await reserve(seller, 102)).status, 409)
const tokens = []
for (let i = 11; i <= 60; i += 5)
  tokens.push(
    ...(await Promise.all(Array.from({ length: 5 }, (_, j) => login(i + j)))),
  )
const keys = tokens.map(() => crypto.randomUUID())
const results = await Promise.all(
  tokens.map((t, i) => reserve(t, 102, keys[i])),
)
assert.equal(results.filter((r) => r.status === 201).length, 1)
assert.equal(results.filter((r) => r.status === 409).length, 49)
const i = results.findIndex((r) => r.status === 201)
const id = results[i].data.id
assert.equal((await reserve(tokens[i], 102, keys[i])).data.id, id)
assert.equal((await reserve(tokens[i], 103, keys[i])).status, 409)
assert.equal((await request('/orders/' + id, buyer)).status, 404)
assert.equal(
  (
    await request(
      '/orders/' + id + '/handover',
      tokens[i],
      {},
      crypto.randomUUID(),
    )
  ).status,
  403,
)
assert.equal(
  (await request('/orders/' + id + '/cancel', seller, {}, crypto.randomUUID()))
    .data.state,
  'CANCELLED',
)
console.log(
  '50 buyers: 1 created, 49 conflicts. Replay, isolation, seller cancellation passed.',
)
const key = crypto.randomUUID()
const retries = await Promise.all(
  Array.from({ length: 8 }, () => reserve(buyer, 103, key)),
)
assert.ok(
  retries.every((r) => r.status === 201 && r.data.id === retries[0].data.id),
)
const hand = (await reserve(buyer, 104)).data
assert.equal(
  (
    await request(
      '/orders/' + hand.id + '/handover',
      seller,
      {},
      crypto.randomUUID(),
    )
  ).data.state,
  'HANDED_OVER',
)
sql(
  'UPDATE trade_order SET expires_at=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE listing_id IN (103,104)',
)
await expect
  .poll(
    () =>
      sql(
        'SELECT GROUP_CONCAT(state ORDER BY listing_id) FROM trade_order WHERE listing_id IN (103,104)',
      ),
    { timeout: 10000 },
  )
  .toBe('EXPIRED,MANUAL_REVIEW')
assert.equal(
  sql(
    "SELECT COUNT(*) FROM listing WHERE (id=103 AND status='ON_SALE' AND active_order_id IS NULL) OR (id=104 AND active_order_id IS NOT NULL AND status<>'ON_SALE')",
  ),
  '2',
)
console.log('8 simultaneous retries and both expiry paths passed.')
const browser = await chromium.launch({ channel: 'msedge' })
try {
  async function open(n, width) {
    const page = await browser.newPage({ viewport: { width, height: 850 } })
    page.setDefaultTimeout(8000)
    await page.route('**/api/v1/**', async (route) => {
      const u = new URL(route.request().url())
      const response = await route.fetch({ url: core + u.pathname + u.search })
      await route.fulfill({ response })
    })
    await page.goto('http://127.0.0.1:5189/')
    await page.getByLabel('学生账号').fill('student' + n)
    await page.getByLabel('密码').fill(env['STARHUB_STUDENT' + n])
    await page.getByRole('button', { name: '登录', exact: true }).click()
    await page.getByRole('button', { name: '登录设备' }).waitFor()
    return page
  }
  const a = await open(1, 390),
    b = await open(3, 1280)
  const click = (p, name) =>
    p.getByRole('button', { name, exact: true }).click()
  async function act(p, name, state) {
    await click(p, name)
    await p.getByRole('dialog').locator('button.primary').click()
    await expect(p.locator('.trade-status h2')).toHaveText(state)
  }
  for (let j = 0; j < 2; j++) {
    await a.evaluate(() => (location.hash = '101'))
    await act(a, '立即预约', '已预约')
    if (!j) await act(a, '取消预约', '已取消')
  }
  const fits = (p) =>
    p.evaluate(
      () =>
        document.documentElement.scrollWidth <= innerWidth &&
        document.querySelector('.trade-product div').clientWidth > 150,
    )
  assert.ok(await fits(a))
  await a.screenshot({ path: '.local/v04-mobile.png', fullPage: true })
  await b.evaluate(() => (location.hash = 'orders/seller'))
  await b.locator('.trade-row').filter({ hasText: '已预约' }).first().click()
  await b.locator('.trade-status').waitFor()
  assert.ok(await fits(b))
  await b.screenshot({ path: '.local/v04-desktop.png', fullPage: true })
  await act(b, '确认交接', '待确认收货')
  await click(a, '刷新')
  await act(a, '确认收货', '已完成')
  assert.equal(sql('SELECT status FROM listing WHERE id=101'), 'SOLD')
  assert.equal(sql('SELECT COUNT(*) FROM order_log'), '12')
  const version = Number(sql('SELECT version FROM listing WHERE id=101'))
  assert.equal(
    (
      await request(
        '/orders',
        buyer,
        { listingId: 101, expectedVersion: version },
        crypto.randomUUID(),
      )
    ).status,
    409,
  )
  assert.equal(
    sql("SELECT COUNT(*) FROM outbox WHERE event_type='OrderChanged'"),
    '12',
  )
  assert.equal(
    sql("SELECT COUNT(*) FROM outbox WHERE event_type='ListingChanged'"),
    '9',
  )
  console.log(
    'Edge buyer + seller flow passed, SOLD, 12 audit entries, 12 order and 9 listing events.',
  )
} finally {
  await browser.close()
}

if (asyncMode) {
  const es = 'http://127.0.0.1:9201/' + env.STARHUB_INDEX
  const document = async id => (await (await fetch(es + '/_doc/' + id)).json())._source
  const wait = async check => {
    for(let n=0;n<60;n++){
      if(await check()) return
      await new Promise(resolve=>setTimeout(resolve,250))
    }
    throw Error('Timed out: ' + check)
  }
  await wait(()=>sql('SELECT COUNT(*) FROM order_notice')==='24')
  // Malformed sale must be quarantined before a subsequent valid publication.
  sql(`INSERT INTO outbox(event_id,event_type,aggregate_id,version,payload,created_at)
    VALUES(UUID(),'ListingChanged',105,99,JSON_OBJECT('id','105','campusId','1','version',99,
    'status','ON_SALE','priceCent','bad','publishedAt','invalid'),UTC_TIMESTAMP(3))`)
  const imageId=crypto.randomUUID().replaceAll('-','')
  sql("INSERT INTO media_object(id,owner_id,storage) VALUES ('"+imageId+"',3,'local')")
  const draft=await request('/listings',seller,{
    title:'异步测试书架',description:'可折叠',categoryId:3,priceCent:1900,imageIds:[imageId],version:0,
  })
  assert.equal(draft.status,200)
  const listing=draft.data.id
  assert.equal((await request('/listings/'+listing+'/submit',seller,{version:1})).status,200)
  const approval=await fetch(core+'/internal/admin/listings/'+listing+'/review',{
    method:'POST',headers:{'X-Internal-Key':env.STARHUB_INTERNAL_KEY,'X-Operator-Id':'1','Content-Type':'application/json'},
    body:JSON.stringify({decision:'APPROVE',version:2}),
  })
  assert.equal(approval.status,200)
  await wait(async()=> (await search(buyer,'异步测试书架')).data.items[0]?.id===listing)
  assert.equal((await document(listing)).version,3)
  assert.equal((await request('/listings/105/price',buyer,{priceCent:8888,version:1})).status,404)
  assert.equal((await request('/me/notices',other)).data.length,0)
  assert.ok((await request('/me/notices',buyer)).data.some(n=>n.state==='COMPLETED'))
  assert.equal((await request('/listings/105/price',seller,{priceCent:8888,version:1})).status,200)
  await wait(async()=> (await document(105)).priceCent===8888)
  assert.equal((await request('/listings/105/withdraw',seller,{version:2})).status,200)
  await wait(async()=> (await document(105)).status==='DRAFT')
  await wait(()=>sql("SELECT COUNT(*) FROM outbox WHERE state<>'SENT'")==='0')
  sql("UPDATE outbox SET state='PENDING' WHERE event_type='OrderChanged' OR (aggregate_id=105 AND version<99)")
  await wait(()=>sql("SELECT COUNT(*) FROM outbox WHERE state<>'SENT'")==='0')
  await new Promise(resolve=>setTimeout(resolve,2200))
  assert.equal(sql('SELECT COUNT(*) FROM order_notice'),'24')
  assert.equal((await document(105)).version,3)
  assert.equal((await search(buyer,'篮球')).data.items.length,0)
  const rebuild=await fetch(env.STARHUB_SEARCH_URL+'/internal/rebuild',{method:'POST',headers:{'X-Internal-Key':env.STARHUB_INTERNAL_KEY}})
  assert.equal(rebuild.status,200)
  assert.equal((await document(105)).status,'DRAFT')
  console.log('V0.5 RabbitMQ delivery, deduplication, price, withdrawal, replay, rebuild and campus search passed.')
}

