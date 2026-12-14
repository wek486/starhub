// V0.15 acceptance (run by infra/test-v15.ps1). Modes:
//   flow     core flows through the gateway on a freshly built environment; records request IDs
//   trace    every recorded request ID is found in each service it passed through (incl. async)
//   verify   the data written by `flow` is still readable (after restore / redeploy / rollback)
// Talks only to the test ports (gateway 8089, core 8121, IM 8145, marketing 8137).
import { readFileSync, writeFileSync, existsSync } from 'node:fs'
import { execFileSync } from 'node:child_process'
import assert from 'node:assert/strict'

const env = process.env
assert.match(env.DB_USER ?? '', /^shv15[a-f0-9]{16}$/, 'Run through infra/test-v15.ps1')
const G = 'http://127.0.0.1:8089'
const MKT = 'http://127.0.0.1:8137'
const STATE = '.local/v15-flow.json'
const ok = (label) => console.log('  ✓ ' + label)
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const key = () => crypto.randomUUID()
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/

async function call(base, path, { token, method, body, headers = {} } = {}) {
  const h = { 'X-StarHub-Client': 'web', ...headers }
  if (body !== undefined) h['Content-Type'] = 'application/json'
  if (token) h.Authorization = 'Bearer ' + token
  const r = await fetch(base + path, { method: method ?? (body !== undefined ? 'POST' : 'GET'), headers: h,
    body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(20000) })
  const raw = await r.text()
  let json = null
  try { json = JSON.parse(raw) } catch {}
  return { status: r.status, data: json?.data, raw, json, id: r.headers.get('x-request-id') }
}
async function login(n) {
  for (let i = 0; i < 10; i++) {
    const r = await call(G, '/api/v1/auth/login', { body: { username: 'student' + n, password: env['STARHUB_STUDENT' + n], campusId: n === 2 ? 2 : 1, device: 'v15' } })
    if (r.status === 200) return r.data.accessToken
    await sleep(500)
  }
  throw Error('login failed')
}
const admin = (path, body) => call(MKT, '/internal/marketing' + path, { body, headers: { 'X-Internal-Key': env.STARHUB_INTERNAL_KEY, 'X-Operator-Id': '1' } })
const iso = (ms) => new Date(Date.now() + ms).toISOString().replace(/\.\d+Z$/, 'Z')

async function flow() {
  console.log('== Core flows on a freshly built environment, all through the gateway')
  const ping = await call(G, '/api/v1/ping')
  assert.equal(ping.data, 'pong')
  assert.match(ping.id, UUID, 'gateway returns a request ID')
  const spoof = await call(G, '/api/v1/ping', { headers: { 'X-Request-Id': '11111111-1111-4111-8111-111111111111' } })
  assert.notEqual(spoof.id, '11111111-1111-4111-8111-111111111111', 'the edge issues its own ID')
  const buyer = await login(1)
  const seller = await login(3)

  // Order: reserve a listing (Core).
  const listing = await call(G, '/api/v1/listings/103', { token: buyer })
  const order = await call(G, '/api/v1/orders', { token: buyer, headers: { 'Idempotency-Key': key() },
    body: { listingId: '103', expectedVersion: listing.data.version } })
  assert.equal(order.status, 201, order.raw)
  assert.equal(order.json.requestId, order.id, 'body and header carry the same ID')

  // Chat: IM creates the conversation after asking Core about the listing (Feign).
  const conv = await call(G, '/api/v1/conversations', { token: buyer, body: { listingId: '102' } })
  assert.ok([200, 201].includes(conv.status), conv.raw)
  const msg = await call(G, `/api/v1/conversations/${conv.data.id}/messages`, { token: buyer,
    body: { clientMsgId: key().replaceAll('-', ''), type: 'TEXT', body: 'V15PRIVATE 还在吗' } })
  assert.ok([200, 201].includes(msg.status), msg.raw)

  // Coupon: claim is accepted over HTTP, issued later by the worker behind RabbitMQ.
  const c = await admin('/campaigns', { shopId: 1, title: 'V0.15 验收券', description: '全链路', startAt: iso(-60_000),
    endAt: iso(30 * 60_000), voucherExpiresAt: iso(2 * 86_400_000), total: 5 })
  assert.equal(c.status, 200, c.raw)
  assert.equal((await admin(`/campaigns/${c.data.id}/warmup`, {})).status, 200)
  const claim = await call(G, `/api/v1/marketing/campaigns/${c.data.id}/claims`, { token: buyer, method: 'POST', headers: { 'Idempotency-Key': key() } })
  assert.equal(claim.status, 202, claim.raw)
  let state
  for (let i = 0; i < 100; i++) {
    state = await call(G, '/api/v1/marketing/claims/' + claim.data.requestId, { token: buyer })
    if (state.data?.state === 'SUCCEEDED') break
    await sleep(200)
  }
  assert.equal(state.data.state, 'SUCCEEDED', state.raw)
  const vouchers = await call(G, '/api/v1/marketing/me/vouchers', { token: buyer })
  assert.ok(JSON.stringify(vouchers.data).includes('V0.15 验收券'))

  writeFileSync(STATE, JSON.stringify({ order: { id: order.id, orderId: order.data.id }, chat: { id: conv.id, msgId: msg.id,
    conversation: conv.data.id, seq: msg.data.message.seq }, claim: { id: claim.id, claimId: claim.data.requestId, campaign: c.data.id } }, null, 2))
  void seller
  ok('ping, login, reserve order, open chat and send a message, claim a coupon (issued via RabbitMQ): all PASS')
}

function grep(id, files) {
  const hits = {}
  for (const f of files) {
    if (!existsSync(f)) continue
    const lines = readFileSync(f, 'utf8').split(/\r?\n/).filter((l) => l.includes(id))
    if (lines.length) hits[f] = lines
  }
  return hits
}

async function trace() {
  console.log('== One request ID across gateway, services, Feign calls and RabbitMQ')
  const s = JSON.parse(readFileSync(STATE, 'utf8'))
  const log = (n) => [`.local/v15-${n}.log`]
  const core = ['.local/v15-core.log', ...listDeploy()]
  const has = (id, files, label) => {
    const h = grep(id, files)
    assert.ok(Object.keys(h).length, `${label}: ${id} not in ${files.join(', ')}`)
    return Object.values(h).flat()
  }
  // Order: gateway access line + Core access line.
  has(s.order.id, log('gateway'), 'order at gateway')
  has(s.order.id, core, 'order at core')
  ok('order: gateway -> Core share one ID')
  // Chat: gateway + IM + the Feign call IM made to Core's internal listing lookup.
  has(s.chat.id, log('gateway'), 'chat at gateway')
  has(s.chat.id, log('im'), 'chat at IM')
  const coreLines = has(s.chat.id, core, 'IM -> Core (Feign)')
  assert.ok(coreLines.some((l) => l.includes('/internal/im/listings/')), 'Core logged the internal lookup under the same ID')
  ok('chat: gateway -> IM -> Core (/internal/im/listings via Feign) share one ID')
  // Claim: gateway + marketing HTTP + the worker that consumed the RabbitMQ message.
  has(s.claim.id, log('gateway'), 'claim at gateway')
  const mkt = has(s.claim.id, log('marketing'), 'claim at marketing')
  assert.ok(mkt.some((l) => l.includes('/claims') && l.includes('status=202')), 'HTTP accept line')
  assert.ok(mkt.some((l) => l.includes('claim ' + s.claim.claimId) && l.includes('result=')), 'worker line after RabbitMQ under the same ID')
  ok('coupon: gateway -> marketing HTTP 202 -> Redis stream -> RabbitMQ -> worker, one ID end to end')
  // The tracing tool shows all of it.
  const out = execFileSync('powershell', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', 'infra/trace.ps1', '-Id', s.claim.id, '-Logs', '.local', '-Filter', 'v15-*.log'], { encoding: 'utf8' })
  assert.ok(out.includes('v15-gateway.log') && out.includes('v15-marketing.log'), out)
  ok('infra/trace.ps1 -Id <request id> lists the lines from every service')
}

function listDeploy() {
  const dir = '.local/v15-deploy/core'
  if (!existsSync(dir)) return []
  return execFileSync('powershell', ['-NoProfile', '-Command', `Get-ChildItem '${dir}' -Filter *.log | ForEach-Object { $_.FullName }`], { encoding: 'utf8' })
    .split(/\r?\n/).filter(Boolean)
}

async function verify() {
  const label = process.argv[3] ?? 'verify'
  const s = JSON.parse(readFileSync(STATE, 'utf8'))
  const buyer = await login(1)
  const order = await call(G, '/api/v1/orders/' + s.order.orderId, { token: buyer })
  assert.equal(order.status, 200, order.raw)
  assert.equal(order.data.state, 'RESERVED')
  const page = await call(G, `/api/v1/conversations/${s.chat.conversation}/messages?afterSeq=${s.chat.seq - 1}&limit=10`, { token: buyer })
  assert.equal(page.status, 200, page.raw)
  assert.ok(page.data.items.some((m) => m.text === 'V15PRIVATE 还在吗'))
  const claim = await call(G, '/api/v1/marketing/claims/' + s.claim.claimId, { token: buyer })
  assert.equal(claim.data.state, 'SUCCEEDED')
  ok(`${label}: login, the reserved order, the chat message and the issued coupon are all there`)
}

const modes = { flow, trace, verify }
const mode = process.argv[2]
if (!modes[mode]) throw Error('mode: ' + Object.keys(modes).join(', '))
await modes[mode]()
