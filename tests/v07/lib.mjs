// Shared helpers for the V0.7 isolated acceptance. Only talks to the test ports, the two test
// schemas, Redis 16382 and the test RabbitMQ vhost created by infra/test-v07.ps1.
import { execFileSync } from 'node:child_process'
import { readFileSync, writeFileSync, existsSync } from 'node:fs'
import assert from 'node:assert/strict'

export const env = process.env
assert.match(env.DB_USER ?? '', /^shv07[a-f0-9]{16}$/, 'Run through infra/test-v07.ps1')
assert.equal(env.MKT_DB_USER, env.DB_USER + 'm', 'marketing test account')
export const SCHEMA = env.DB_USER
export const MKT = env.MKT_DB_USER
export const PORTS = {
  core: 'http://127.0.0.1:8114',
  gateway: 'http://127.0.0.1:8082',
  a: 'http://127.0.0.1:8132',
  b: 'http://127.0.0.1:8133',
}
export const REDIS_PORT = '16382'
export const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

function mysql(user, password, schema, query) {
  return execFileSync(
    'mysql',
    ['--no-defaults', '--protocol=TCP', '-h127.0.0.1', '-P13306', '-u' + user, schema,
      '--default-character-set=utf8mb4', '-N', '-B', '-e', query],
    { encoding: 'utf8', env: { ...env, MYSQL_PWD: password }, maxBuffer: 64 * 1024 * 1024 },
  ).trim()
}
/** Core test schema (own account). */
export const coreSql = (q) => mysql(SCHEMA, env.DB_PASSWORD, SCHEMA, q)
/** Marketing test schema, read through the marketing service's own least-privilege account. */
export const sql = (q) => mysql(MKT, env.MKT_DB_PASSWORD, MKT, q)
export const num = (q) => Number(sql(q) || 0)

export function redis(...args) {
  // stdin keeps the {campaignId} hash tag intact (the Windows CLI expands braces on its command line).
  const input = args.map((value) => JSON.stringify(String(value))).join(' ') + '\n'
  return execFileSync('redis-cli', ['-p', REDIS_PORT, '--raw'], { input, encoding: 'utf8' }).trim()
}
export const key = (campaign, part) => `starhub:mkt:{${campaign}}:${part}`

/** Ready + unacknowledged messages in the claim queue of the test vhost. */
export function queueDepth() {
  const ctl = env.RABBITMQ_CTL
  const out = execFileSync('cmd.exe', ['/d', '/c', ctl, 'list_queues', '-p', SCHEMA, '--quiet', '--no-table-headers',
    'name', 'messages_ready', 'messages_unacknowledged'], { encoding: 'utf8' })
  for (const line of out.split(/\r?\n/)) {
    const [name, ready, unacked] = line.trim().split(/\s+/)
    if (name === 'starhub.marketing.claims') return { ready: Number(ready), unacked: Number(unacked) }
  }
  return { ready: 0, unacked: 0, missing: true }
}

export async function call(base, path, { token, method, body, headers = {}, timeout = 15000 } = {}) {
  const h = { 'X-StarHub-Client': 'web', ...headers }
  if (body !== undefined) h['Content-Type'] = 'application/json'
  if (token) h.Authorization = 'Bearer ' + token
  const started = performance.now()
  try {
    const response = await fetch(base + path, {
      method: method ?? (body !== undefined ? 'POST' : 'GET'),
      headers: h,
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(timeout),
    })
    const raw = await response.text()
    let json = null
    try { json = JSON.parse(raw) } catch {}
    return { status: response.status, body: json, data: json?.data, ms: performance.now() - started }
  } catch (error) {
    return { status: 0, error: String(error), ms: performance.now() - started }
  }
}

/** Administrator command through the marketing internal API (what the RuoYi module calls). */
export async function admin(base, path, { method = 'GET', body } = {}) {
  const r = await call(base, '/internal/marketing' + path, {
    method: body !== undefined && method === 'GET' ? 'POST' : method,
    body,
    headers: { 'X-Internal-Key': env.STARHUB_INTERNAL_KEY, 'X-Operator-Id': '1' },
  })
  return r
}

export async function login(base, username, campusId, password) {
  for (let attempt = 0; attempt < 3; attempt++) {
    const r = await call(base, '/api/v1/auth/login', {
      body: { username, password, campusId, device: 'v07' }, timeout: 30000,
    })
    if (r.status === 200) return r.data.accessToken
    if (r.status !== 0 && r.status < 500) throw Error(`login ${username}: ${r.status}`)
    await sleep(500)
  }
  throw Error('login failed ' + username)
}
export const student = (n) => login(PORTS.gateway, 'student' + n, n === 2 ? 2 : 1, env['STARHUB_STUDENT' + n])
export const testUser = (id) => login(PORTS.gateway, 'v07u' + id, 1, env.STARHUB_STUDENT1)

export async function pool(items, concurrency, work) {
  const results = new Array(items.length)
  let next = 0
  await Promise.all(Array.from({ length: Math.min(concurrency, items.length) }, async () => {
    while (true) {
      const i = next++
      if (i >= items.length) return
      results[i] = await work(items[i], i)
    }
  }))
  return results
}

export async function waitFor(check, label, timeout = 60000) {
  const end = Date.now() + timeout
  let last
  while (Date.now() < end) {
    last = await check()
    if (last === true) return
    await sleep(500)
  }
  throw Error('Timed out: ' + label + (last && last !== true ? ' ' + JSON.stringify(last) : ''))
}

export function iso(offsetMs) {
  return new Date(Date.now() + offsetMs).toISOString()
}

export async function campaign(base, { total, startIn = -60_000, length = 30 * 60_000, title = 'V0.7 测试券', shopId = 1 }) {
  const r = await admin(base, '/campaigns', {
    method: 'POST',
    body: { shopId, title, description: '隔离验收', startAt: iso(startIn), endAt: iso(startIn + length),
      voucherExpiresAt: iso(startIn + length + 86_400_000), total },
  })
  assert.equal(r.status, 200, 'create campaign ' + JSON.stringify(r.body))
  return r.data
}
export async function warm(base, id) {
  const r = await admin(base, `/campaigns/${id}/warmup`, { method: 'POST', body: {} })
  assert.equal(r.status, 200, 'warmup ' + JSON.stringify(r.body))
  return r.data
}

export const claimPath = (id) => `/api/v1/marketing/campaigns/${id}/claims`
export const claim = (base, id, token, idempotencyKey) =>
  call(base, claimPath(id), { method: 'POST', token, headers: { 'Idempotency-Key': idempotencyKey } })

/** Final ledger used by every convergence assertion. */
export function ledger(id) {
  const row = sql(`SELECT
      (SELECT COUNT(*) FROM voucher WHERE campaign_id=${id}),
      (SELECT COUNT(DISTINCT user_id) FROM voucher WHERE campaign_id=${id}),
      (SELECT remaining FROM campaign WHERE id=${id}),
      (SELECT total FROM campaign WHERE id=${id}),
      (SELECT COUNT(*) - COUNT(DISTINCT user_id) FROM voucher WHERE campaign_id=${id}),
      (SELECT COUNT(*) - COUNT(DISTINCT request_id) FROM voucher WHERE campaign_id=${id}),
      (SELECT COUNT(*) FROM claim_request WHERE campaign_id=${id} AND state IN ('PROCESSING','RECONCILING')),
      (SELECT COUNT(*) FROM claim_request WHERE campaign_id=${id} AND state='FAILED'),
      (SELECT COUNT(*) FROM campaign_event WHERE campaign_id=${id} AND type='CLAIM_SUCCEEDED')`).split(/\s+/).map(Number)
  const [vouchers, holders, remaining, total, duplicateHolders, duplicateRequests, unresolved, failed, successEvents] = row
  const stock = redis('GET', key(id, 'stock'))
  const pendingLine = redis('XPENDING', key(id, 'stream'), 'relay').split(/\r?\n/)[0]
  const accepted = Number(redis('HLEN', key(id, 'users')))
  const streamLength = Number(redis('XLEN', key(id, 'stream')))
  return {
    vouchers, holders, remaining, total, duplicateHolders, duplicateRequests, unresolved, failed, successEvents,
    oversold: Math.max(0, vouchers - total) + (remaining < 0 ? -remaining : 0),
    redisStock: stock === '' ? null : Number(stock), redisHolders: accepted,
    streamLength, streamPending: Number(pendingLine || 0), queue: queueDepth(),
  }
}

/** Waits until every accepted reservation has a persisted terminal result and nothing is in flight. */
export async function converge(id, accepted, timeout = 120000) {
  const started = Date.now()
  await waitFor(() => {
    const l = ledger(id)
    const persisted = num(`SELECT COUNT(*) FROM claim_request WHERE campaign_id=${id} AND state IN ('SUCCEEDED','FAILED')`)
    return (persisted >= accepted && l.unresolved === 0 && l.streamPending === 0 && l.queue.ready === 0 &&
      l.queue.unacked === 0) || { persisted, accepted, ...l }
  }, 'convergence of campaign ' + id, timeout)
  return Date.now() - started
}

const stateFile = () => '.local/' + SCHEMA + '-state.json'
export function saveState(state) { writeFileSync(stateFile(), JSON.stringify(state)) }
export function loadState() { return existsSync(stateFile()) ? JSON.parse(readFileSync(stateFile(), 'utf8')) : {} }

export function percentile(sorted, p) {
  if (!sorted.length) return 0
  return sorted[Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1)]
}
