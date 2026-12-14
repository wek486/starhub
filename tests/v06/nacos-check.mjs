// V0.6 Nacos-mode checks, run by infra/test-v06.ps1 -Nacos after search-check.mjs. Everything is isolated:
// discovery group <schema> and a config namespace <schema> created (and later deleted) by the script, so
// the shared STARHUB group, the public namespace and the demo's starhub-search.properties are never read
// for writing or changed.
//   - registration of gateway, core A, both search instances and marketing in the test group
//   - Core A → search over OpenFeign POST + LoadBalancer: both search instances serve real queries
//   - hot config refresh of starhub.search.limit in the test namespace (both instances pick it up)
//   - search instance offline/online through Nacos while a cursor is being paged (PIT shared in ES)
//   - gateway dynamic routing: marketing route follows the registry (disabled → 503, enabled → 200)
import assert from 'node:assert/strict'
import { readFileSync, existsSync } from 'node:fs'
import { PORTS, call, env, login, waitFor } from './lib.mjs'

const NACOS = 'http://127.0.0.1:8848/nacos/v3'
const GROUP = env.DB_USER
const NS = env.STARHUB_NACOS_CONFIG_NS
assert.match(NS ?? '', /^shv06[a-f0-9]{16}$/, 'isolated config namespace')
const { gateway } = PORTS
const log = (label) => console.log('PASS ' + label)
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

async function token() {
  const r = await fetch(NACOS + '/auth/user/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({ username: 'nacos', password: env.STARHUB_NACOS_PASSWORD }),
  })
  assert.equal(r.status, 200, 'nacos login')
  return (await r.json()).accessToken
}
const accessToken = await token()
async function nacos(method, path, params) {
  const url = NACOS + path + (method === 'GET' || method === 'DELETE' || method === 'PUT' ? '?' + new URLSearchParams(params) : '')
  const r = await fetch(url, {
    method,
    headers: { accessToken, ...(method === 'POST' ? { 'Content-Type': 'application/x-www-form-urlencoded' } : {}) },
    body: method === 'POST' ? new URLSearchParams(params) : undefined,
  })
  const body = await r.json().catch(() => null)
  assert.equal(r.status, 200, `${method} ${path} ${JSON.stringify(body)}`)
  return body
}
const instances = async (service) =>
  (await nacos('GET', '/admin/ns/instance/list', { serviceName: 'starhub-' + service, groupName: GROUP })).data ?? []
const active = async (service) =>
  (await instances(service)).filter((i) => i.healthy && i.enabled && i.ip === '127.0.0.1').map((i) => i.port).sort().join(',')
async function setEnabled(service, port, enabled) {
  const r = await nacos('PUT', '/admin/ns/instance/partial', {
    groupName: GROUP, serviceName: 'starhub-' + service, ip: '127.0.0.1', port, clusterName: 'DEFAULT', ephemeral: 'true',
    enabled: String(enabled),
  })
  assert.equal(r.code, 0, 'instance update ' + JSON.stringify(r))
}
async function publishLimit(limit) {
  const r = await nacos('POST', '/admin/cs/config', {
    namespaceId: NS, groupName: 'STARHUB', dataId: 'starhub-search.properties', content: 'starhub.search.limit=' + limit,
    type: 'properties',
  })
  assert.equal(r.code, 0, 'config publish ' + JSON.stringify(r))
}
const lines = (name, limit) => {
  const file = `.local/v06-${name}.log`
  if (!existsSync(file)) return 0
  const pattern = new RegExp(`search instance=\\d+ limit=${limit} hits=`, 'g')
  return (readFileSync(file, 'utf8').match(pattern) ?? []).length
}

// 1. Registration in the isolated group.
const expected = { gateway: '8081', core: '8111', search: '8123,8124', marketing: '8131' }
for (const [service, ports] of Object.entries(expected)) {
  await waitFor(async () => (await active(service)) === ports, `${service} registered on ${ports}`, 30000)
}
{
  // The shared group must not contain the test core (Nacos answers 404 when the service is absent there).
  const r = await fetch(NACOS + '/admin/ns/instance/list?' + new URLSearchParams({ serviceName: 'starhub-core', groupName: 'STARHUB' }), { headers: { accessToken } })
  const body = await r.json().catch(() => null)
  const inShared = r.status === 200 && Array.isArray(body?.data) && body.data.some((i) => i.port === 8111)
  assert.equal(inShared, false, 'test instances stay out of the shared STARHUB group')
}
log(`registration in group ${GROUP}: gateway 8081, core 8111, search 8123+8124, marketing 8131`)

// 2. Feign POST through the LoadBalancer reaches both search instances with real results.
const student = await login(gateway, 1)
const searchOnce = async (size = 20, extra = '') => {
  const r = await call(gateway, `/api/v1/search/listings?q=${encodeURIComponent('耳机')}&sort=latest&size=${size}${extra}`, { token: student })
  assert.equal(r.status, 200, JSON.stringify(r.body))
  assert.equal(r.data.degraded, false, 'search must not degrade')
  return r.data
}
let a0 = lines('search-a', 100), b0 = lines('search-b', 100)
let sample
for (let i = 0; i < 12; i++) sample = await searchOnce()
const a1 = lines('search-a', 100) - a0, b1 = lines('search-b', 100) - b0
assert.ok(a1 > 0 && b1 > 0, `round robin: 8123=${a1} 8124=${b1}`)
assert.ok(sample.items.length > 0 && sample.total > 0)
const suggest = await call(gateway, '/api/v1/search/suggest?q=' + encodeURIComponent('耳'), { token: student })
assert.equal(suggest.status, 200)
assert.ok(suggest.data.items.length > 0 && suggest.data.degraded !== true, 'suggest (POST /internal/search/suggest) returns titles')
if (sample.nextCursor) {
  const released = await call(gateway, '/api/v1/search/release', { token: student, body: { cursor: sample.nextCursor } })
  assert.ok([200, 204].includes(released.status), 'release (POST /internal/search/release) ' + released.status)
}
log(`OpenFeign POST listings/suggest/release over LoadBalancer: 12 searches → 8123=${a1}, 8124=${b1} calls, total=${sample.total}`)

// 3. Hot refresh of the isolated configuration.
await publishLimit(7)
await waitFor(async () => (await searchOnce()).items.length <= 7 && lines('search-a', 7) > 0 && lines('search-b', 7) > 0,
  'both instances apply limit=7', 40000)
for (let i = 0; i < 6; i++) assert.ok((await searchOnce()).items.length <= 7)
await publishLimit(100)
await waitFor(async () => (await searchOnce()).items.length === Math.min(20, sample.total), 'limit back to 100', 40000)
log('Nacos config refresh in the test namespace: limit 100 → 7 on both instances without restart → 100')

// 4. Instance offline/online while paging one cursor.
let page = await searchOnce(10)
assert.ok(page.nextCursor, 'enough hits for several pages')
const seen = new Set(page.items.map((i) => i.id))
try {
  await setEnabled('search', 8123, false)
  await waitFor(async () => (await active('search')) === '8124', 'search-a offline', 20000)
  await sleep(1500)
  a0 = lines('search-a', 100); b0 = lines('search-b', 100)
  page = await searchOnce(10, '&cursor=' + encodeURIComponent(page.nextCursor))
  for (const i of page.items) { assert.ok(!seen.has(i.id), 'no duplicate across pages'); seen.add(i.id) }
  for (let i = 0; i < 4; i++) await searchOnce()
  assert.equal(lines('search-a', 100) - a0, 0, 'disabled instance receives no traffic')
  assert.ok(lines('search-b', 100) - b0 >= 5)
  await setEnabled('search', 8123, true)
  await setEnabled('search', 8124, false)
  await waitFor(async () => (await active('search')) === '8123', 'search-b offline', 20000)
  await sleep(1500)
  b0 = lines('search-b', 100)
  if (page.nextCursor) {
    page = await searchOnce(10, '&cursor=' + encodeURIComponent(page.nextCursor))
    for (const i of page.items) { assert.ok(!seen.has(i.id), 'no duplicate across pages'); seen.add(i.id) }
  }
  assert.equal(lines('search-b', 100) - b0, 0, 'second disabled instance receives no traffic')
} finally {
  await setEnabled('search', 8123, true)
  await setEnabled('search', 8124, true)
}
await waitFor(async () => (await active('search')) === '8123,8124', 'both search instances back', 20000)
a0 = lines('search-a', 100); b0 = lines('search-b', 100)
for (let i = 0; i < 8; i++) await searchOnce()
assert.ok(lines('search-a', 100) > a0 && lines('search-b', 100) > b0, 'traffic on both after recovery')
log(`offline/online through Nacos: one cursor paged on 8123 → 8124 → 8123 (${seen.size} distinct items), both serve again`)

// 5. Gateway routes follow the registry.
try {
  await setEnabled('marketing', 8131, false)
  await waitFor(async () => (await call(gateway, '/api/v1/marketing/health')).status === 503, 'gateway sees no marketing instance', 20000)
} finally {
  await setEnabled('marketing', 8131, true)
}
await waitFor(async () => (await call(gateway, '/api/v1/marketing/health')).data?.status === 'UP', 'marketing route back', 20000)
const campaigns = await call(gateway, '/api/v1/marketing/campaigns', { token: student })
assert.equal(campaigns.status, 200, 'authenticated marketing call through lb://starhub-marketing')
await call(gateway, '/api/v1/auth/logout', { method: 'POST', token: student })
log('gateway lb:// routes follow Nacos: marketing disabled → 503, enabled → 200; marketing → core over Feign + LB')
console.log('V0.6 Nacos isolated checks passed.')
