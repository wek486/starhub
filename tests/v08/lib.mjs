// Shared helpers for the V0.8 isolated acceptance. Only talks to the test ports, the two test
// schemas, Redis 16383 and the RabbitMQ vhost created by infra/test-v08.ps1.
import { execFileSync } from 'node:child_process'
import { readFileSync, writeFileSync, existsSync, readdirSync } from 'node:fs'
import assert from 'node:assert/strict'

export const env = process.env
assert.match(env.DB_USER ?? '', /^shv08[a-f0-9]{16}$/, 'Run through infra/test-v08.ps1')
assert.equal(env.MKT_DB_USER, env.DB_USER + 'm', 'marketing test account')
export const SCHEMA = env.DB_USER
export const MKT = env.MKT_DB_USER
export const PORTS = {
  core: 'http://127.0.0.1:8115',
  gateway: 'http://127.0.0.1:8083',
  a: 'http://127.0.0.1:8134',
  b: 'http://127.0.0.1:8135',
}
export const REDIS_PORT = '16383'
export const CODE = /^[A-HJ-NP-Z2-9]{12}$/
export const MASKED = /^[A-HJ-NP-Z2-9]{2}•{8}[A-HJ-NP-Z2-9]{2}$/
export const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
export const ok = (label) => console.log('  ✓ ' + label)

function mysql(user, password, schema, query) {
  return execFileSync(
    'mysql',
    ['--no-defaults', '--protocol=TCP', '-h127.0.0.1', '-P13306', '-u' + user, schema,
      '--default-character-set=utf8mb4', '-N', '-B', '-e', query],
    { encoding: 'utf8', env: { ...env, MYSQL_PWD: password }, maxBuffer: 64 * 1024 * 1024 },
  ).trim()
}
/** Marketing test schema, read through the marketing service's own least-privilege account. */
export const sql = (q) => mysql(MKT, env.MKT_DB_PASSWORD, MKT, q)
export const num = (q) => Number(sql(q) || 0)

export function redis(...args) {
  // stdin keeps the {campaignId} hash tag intact (the Windows CLI expands braces on its command line).
  const input = args.map((value) => JSON.stringify(String(value))).join(' ') + '\n'
  return execFileSync('redis-cli', ['-p', REDIS_PORT, '--raw'], { input, encoding: 'utf8' }).trim()
}
export const key = (campaign, part) => `starhub:mkt:{${campaign}}:${part}`
/** Simulates the loss of one campaign's Redis state (meta, stock, holders, requests and stream). */
export function loseRedis(campaign) {
  const keys = redis('KEYS', `starhub:mkt:{${campaign}}:*`).split(/\r?\n/).filter(Boolean)
  for (const k of keys) redis('DEL', k)
  return keys.length
}

/** Ready + unacknowledged messages in the claim queue of the test vhost (shared by all campaigns). */
export function queueDepth() {
  const out = execFileSync('cmd.exe', ['/d', '/c', env.RABBITMQ_CTL, 'list_queues', '-p', SCHEMA, '--quiet',
    '--no-table-headers', 'name', 'messages_ready', 'messages_unacknowledged'], { encoding: 'utf8' })
  for (const line of out.split(/\r?\n/)) {
    const [name, ready, unacked] = line.trim().split(/\s+/)
    if (name === 'starhub.marketing.claims') return { ready: Number(ready), unacked: Number(unacked) }
  }
  return { ready: 0, unacked: 0, missing: true }
}

/** A synthetic client address per simulated device: the gateway trusts X-Forwarded-For from loopback. */
export const xff = (n) => `10.${(n >> 16) & 255}.${(n >> 8) & 255}.${n & 255}`

export async function call(base, path, { token, method, body, headers = {}, timeout = 15000, ip } = {}) {
  const h = { 'X-StarHub-Client': 'web', ...headers }
  if (body !== undefined) h['Content-Type'] = 'application/json'
  if (token) h.Authorization = 'Bearer ' + token
  if (ip) h['X-Forwarded-For'] = ip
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
    return {
      status: response.status, body: json, data: json?.data, ms: performance.now() - started,
      retryAfter: Number(response.headers.get('Retry-After')) || 0, raw,
    }
  } catch (error) {
    return { status: 0, error: String(error), ms: performance.now() - started }
  }
}

/**
 * What the web client does on 429: wait Retry-After plus jitter and send the same request again with
 * the same Idempotency-Key. Returns the final response plus the number of rate-limited attempts.
 */
export async function withBackoff(send, { maxAttempts = 8 } = {}) {
  let limited = 0, r
  for (let attempt = 0; attempt < maxAttempts; attempt++) {
    r = await send()
    if (r.status !== 429) break
    limited++
    await sleep((r.retryAfter || 1) * 1000 + Math.random() * 400)
  }
  return { ...r, limited }
}

/** Administrator command through the marketing internal API (what the RuoYi module calls). */
export async function admin(base, path, { method = 'GET', body, timeout = 30000 } = {}) {
  return call(base, '/internal/marketing' + path, {
    method: body !== undefined && method === 'GET' ? 'POST' : method,
    body,
    timeout,
    headers: { 'X-Internal-Key': env.STARHUB_INTERNAL_KEY, 'X-Operator-Id': '1' },
  })
}

export async function login(base, username, campusId, password) {
  for (let attempt = 0; attempt < 5; attempt++) {
    const r = await call(base, '/api/v1/auth/login', {
      body: { username, password, campusId, device: 'v08' }, timeout: 30000,
      ip: xff(1_000_000 + (username.length * 7919 + attempt)),
    })
    if (r.status === 200) return r.data.accessToken
    if (r.status === 429) { await sleep((r.retryAfter || 1) * 1000); continue }
    if (r.status !== 0 && r.status < 500) throw Error(`login ${username}: ${r.status}`)
    await sleep(500)
  }
  throw Error('login failed ' + username)
}
export const student = (n) => login(PORTS.gateway, 'student' + n, n === 2 ? 2 : 1, env['STARHUB_STUDENT' + n])
export const testUser = (id) => login(PORTS.gateway, 'v08u' + id, 1, env.STARHUB_STUDENT1)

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

export const iso = (offsetMs) => new Date(Date.now() + offsetMs).toISOString()

export async function campaign(base, { total, startIn = -60_000, length = 30 * 60_000, title = 'V0.8 测试券', shopId = 1,
  voucherFor = 86_400_000 }) {
  const r = await admin(base, '/campaigns', {
    method: 'POST',
    body: { shopId, title, description: '隔离验收', startAt: iso(startIn), endAt: iso(startIn + length),
      voucherExpiresAt: iso(startIn + length + voucherFor), total },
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
export const claim = (base, id, token, idempotencyKey, ip) =>
  call(base, claimPath(id), { method: 'POST', token, headers: { 'Idempotency-Key': idempotencyKey }, ip })

export async function settle(base, token, requestId, timeout = 30000) {
  let last
  await waitFor(async () => {
    last = await call(base, '/api/v1/marketing/claims/' + requestId, { token })
    return (last.status === 200 && ['SUCCEEDED', 'FAILED'].includes(last.data.state)) || last.body
  }, 'result ' + requestId, timeout)
  return last.data
}

/** Claims one voucher for a student and returns { requestId, voucherId, code } (code from the owner-only endpoint). */
export async function voucherFor(base, campaignId, token) {
  const r = await claim(base, campaignId, token, 'v-' + crypto.randomUUID())
  assert.equal(r.status, 202, 'claim ' + JSON.stringify(r.body))
  const done = await settle(base, token, r.data.requestId)
  assert.equal(done.state, 'SUCCEEDED', JSON.stringify(done))
  assert.match(done.voucher.code, MASKED, 'claim result shows a masked code')
  const shown = await call(base, `/api/v1/marketing/me/vouchers/${done.voucher.id}/code`, { token })
  assert.equal(shown.status, 200, JSON.stringify(shown.body))
  assert.match(shown.data.code, CODE)
  return { requestId: r.data.requestId, voucherId: done.voucher.id, code: shown.data.code }
}

export const redeem = (base, token, shopId, code, idempotencyKey, ip) =>
  call(base, '/api/v1/merchant/vouchers/redeem', {
    token, body: { shopId, code }, ip, headers: idempotencyKey ? { 'Idempotency-Key': idempotencyKey } : {},
  })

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
      (SELECT COUNT(*) FROM campaign_event WHERE campaign_id=${id} AND type='CLAIM_SUCCEEDED'),
      (SELECT COUNT(*) FROM claim_compensation WHERE campaign_id=${id} AND state IN ('PENDING','VERIFY','HELD'))`)
    .split(/\s+/).map(Number)
  const [vouchers, holders, remaining, total, duplicateHolders, duplicateRequests, unresolved, failed, successEvents,
    openCompensations] = row
  const stock = redis('GET', key(id, 'stock'))
  const pendingLine = redis('XPENDING', key(id, 'stream'), 'relay').split(/\r?\n/)[0]
  return {
    vouchers, holders, remaining, total, duplicateHolders, duplicateRequests, unresolved, failed, successEvents,
    openCompensations,
    oversold: Math.max(0, vouchers - total) + (remaining < 0 ? -remaining : 0),
    balanced: remaining + vouchers === total,
    redisStock: stock === '' ? null : Number(stock), redisHolders: Number(redis('HLEN', key(id, 'users')) || 0),
    streamLength: Number(redis('XLEN', key(id, 'stream')) || 0), streamPending: Number(pendingLine || 0),
    queue: queueDepth(),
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

/** Read-only reconciliation through the internal API. */
export async function reconcile(base, id) {
  const r = await admin(base, `/campaigns/${id}/reconcile`, { method: 'POST', body: {} })
  assert.equal(r.status, 200, 'reconcile ' + JSON.stringify(r.body))
  return r.data
}

const stateFile = () => '.local/' + SCHEMA + '-state.json'
export function saveState(state) { writeFileSync(stateFile(), JSON.stringify(state)) }
export function loadState() { return existsSync(stateFile()) ? JSON.parse(readFileSync(stateFile(), 'utf8')) : {} }
export function remember(name, value) { saveState({ ...loadState(), [name]: value }) }

/** Full usable codes must never appear in service logs. */
export function codesInLogs(codes) {
  const hits = []
  for (const file of readdirSync('.local').filter((f) => /^v08-.*\.(log|err)$/.test(f))) {
    const text = readFileSync('.local/' + file, 'utf8')
    for (const code of codes) if (text.includes(code)) hits.push(file + ': ' + code.slice(0, 2) + '…')
  }
  return hits
}

export function percentile(sorted, p) {
  if (!sorted.length) return 0
  return sorted[Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1)]
}
export function latency(values) {
  const sorted = [...values].sort((a, b) => a - b)
  return {
    count: sorted.length,
    p50: Math.round(percentile(sorted, 50)), p95: Math.round(percentile(sorted, 95)),
    p99: Math.round(percentile(sorted, 99)), max: Math.round(sorted.at(-1) ?? 0),
  }
}
