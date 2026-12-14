// Shared helpers for the V0.9 chat acceptance (infra/test-v09.ps1). Only talks to the test ports, the
// two test schemas (Core shv09<hex16>, IM shv09<hex16>i) and the test Redis on 16384.
import { execFileSync } from 'node:child_process'
import { readFileSync, writeFileSync, existsSync, readdirSync } from 'node:fs'
import http from 'node:http'
import assert from 'node:assert/strict'
import * as E from '../../apps/web/src/im/engine.ts'

export { E }
export const env = process.env
assert.match(env.DB_USER ?? '', /^shv09[a-f0-9]{16}$/, 'Run through infra/test-v09.ps1')
assert.equal(env.IM_DB_USER, env.DB_USER + 'i', 'IM test account')
export const SCHEMA = env.DB_USER
export const IM = env.IM_DB_USER
export const PORTS = {
  core: 'http://127.0.0.1:8116',
  gateway: 'http://127.0.0.1:8084',
  a: 'http://127.0.0.1:8141',
  b: 'http://127.0.0.1:8142',
}
export const REDIS_PORT = '16384'
/** Every chat text written by the acceptance carries this marker; the log scan looks for it. */
export const PRIVATE = 'V09PRIVATE'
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
/** IM test schema through the IM service's own least-privilege account (SELECT/INSERT/UPDATE). */
export const imSql = (q) => mysql(IM, env.IM_DB_PASSWORD, IM, q)
export const imNum = (q) => Number(imSql(q) || 0)
/** Core test schema (listing state changes for the read-only rules). */
export const coreSql = (q) => mysql(SCHEMA, env.DB_PASSWORD, SCHEMA, q)

export function redis(...args) {
  const input = args.map((value) => JSON.stringify(String(value))).join(' ') + '\n'
  return execFileSync('redis-cli', ['-p', REDIS_PORT, '--raw'], { input, encoding: 'utf8' }).trim()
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
    return {
      status: response.status, body: json, data: json?.data, ms: performance.now() - started,
      retryAfter: Number(response.headers.get('Retry-After')) || 0, raw,
      cookie: response.headers.get('set-cookie') ?? '',
    }
  } catch (error) {
    return { status: 0, error: String(error), ms: performance.now() - started }
  }
}

/** Logs in directly at Core (no gateway login limits). Returns { token, sid, user }. */
export async function login(username, campusId, password, device = 'v09') {
  for (let attempt = 0; attempt < 6; attempt++) {
    const r = await call(PORTS.core, '/api/v1/auth/login', { body: { username, password, campusId, device }, timeout: 30000 })
    if (r.status === 200) {
      const token = r.data.accessToken
      const sessions = await call(PORTS.core, '/api/v1/me/sessions', { token })
      const sid = sessions.data?.find((s) => s.current)?.sid
      return { token, sid, user: r.data.user.id }
    }
    if (r.status === 429) { await sleep((r.retryAfter || 2) * 1000); continue }
    if (r.status !== 0 && r.status < 500) throw Error(`login ${username}: ${r.status}`)
    await sleep(500)
  }
  throw Error('login failed ' + username)
}
export const student = (n, device) => login('student' + n, n === 2 ? 2 : 1, env['STARHUB_STUDENT' + n], device)
/** Extra campus-1 students created by the run (password of student1). */
export const testUser = (id, device) => login('v09u' + id, 1, env.STARHUB_STUDENT1, device)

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

export async function waitFor(check, label, timeout = 30000, step = 50) {
  const end = Date.now() + timeout
  let last
  while (Date.now() < end) {
    last = await check()
    if (last === true) return
    await sleep(step)
  }
  throw Error('Timed out: ' + label + (last && last !== true ? ' ' + JSON.stringify(last).slice(0, 400) : ''))
}

// ---------- chat API ----------
export const open = (base, token, listingId) => call(base, '/api/v1/conversations', { token, body: { listingId: String(listingId) } })
export const send = (base, token, c, clientMsgId, type, body) =>
  call(base, `/api/v1/conversations/${c}/messages`, { token, body: { clientMsgId, type, body } })
export const text = (base, token, c, value, clientMsgId = cid()) => send(base, token, c, clientMsgId, 'TEXT', value)
export const page = (base, token, c, q) => call(base, `/api/v1/conversations/${c}/messages?${q}`, { token })
export const read = (base, token, c, readSeq) => call(base, `/api/v1/conversations/${c}/read`, { token, body: { readSeq } })
export const unread = (base, token) => call(base, '/api/v1/im/unread', { token })
export const view = (base, token, c) => call(base, `/api/v1/conversations/${c}`, { token })
export const cid = () => crypto.randomUUID().replaceAll('-', '')

/** All messages of one conversation from the IM database, ascending by seq. */
export function dbMessages(c) {
  const out = imSql(`SELECT seq, sender_id, client_msg_id, type, HEX(body) FROM message WHERE conversation_id=${Number(c)} ORDER BY seq`)
  return out ? out.split(/\r?\n/).map((line) => {
    const [seq, sender, clientMsgId, type, hex] = line.split('\t')
    return { seq: Number(seq), senderId: sender, clientMsgId, type, body: Buffer.from(hex, 'hex').toString('utf8') }
  }) : []
}

/** Pages afterSeq with the given size until the server has no more, like the web client does. */
export async function syncAll(base, token, c, t, limit = 10, onPage) {
  let pages = 0
  while (E.behind(t) || pages === 0) {
    const r = await page(base, token, c, `afterSeq=${t.last}&limit=${limit}`)
    assert.equal(r.status, 200, 'sync page ' + JSON.stringify(r.body))
    pages++
    E.merge(t, r.data)
    if (onPage) await onPage(pages, r.data)
    if (!r.data.hasMore && !r.data.items.length) { t.known = t.last; t.buffer.clear() }
    if (!r.data.hasMore && !E.behind(t)) break
    if (pages > 5000) throw Error('sync did not finish')
  }
  return pages
}

// ---------- WebSocket ----------
export class Sock {
  constructor(label) {
    this.label = label
    this.frames = []
    this.closed = null
  }
  static async open(base, token, label = 'sock', wsBase = base.replace(/^http/, 'ws')) {
    const t = await call(base, '/api/v1/im/tickets', { token, method: 'POST' })
    assert.equal(t.status, 200, label + ' ticket ' + JSON.stringify(t.body))
    const s = new Sock(label)
    s.ticket = t.data.ticket
    s.connect(wsBase + t.data.path)
    await s.opened
    s.send({ t: 'auth', ticket: t.data.ticket })
    await waitFor(() => !!s.ready || (s.closed && { closed: s.closed }), label + ' ready', 8000)
    return s
  }
  /** A raw socket that has not authenticated yet (for ticket and timeout checks). */
  static raw(url, label = 'raw') {
    const s = new Sock(label)
    s.connect(url)
    return s
  }
  connect(url) {
    this.ws = new WebSocket(url)
    this.opened = new Promise((resolve, reject) => {
      this.ws.onopen = resolve
      this.ws.onerror = (e) => reject(Error(this.label + ' socket error ' + (e?.message ?? '')))
    })
    this.opened.catch(() => {})
    this.ws.onmessage = (e) => {
      const f = JSON.parse(String(e.data))
      if (f.t === 'ready') this.ready = f
      this.frames.push({ ...f, at: performance.now() })
    }
    this.ws.onclose = (e) => { this.closed = { code: e.code, reason: e.reason } }
  }
  send(f) { this.ws.send(JSON.stringify(f)) }
  msgs(c) { return this.frames.filter((f) => f.t === 'msg' && f.c === String(c)).map((f) => f.m) }
  async frame(pred, label, timeout = 8000) {
    let found
    await waitFor(() => !!(found = this.frames.find(pred)) || (this.closed && { closed: this.closed }), this.label + ' ' + label, timeout, 20)
    return found
  }
  async sync() {
    const n = this.frames.length
    this.send({ t: 'sync' })
    await waitFor(() => this.frames.slice(n).some((f) => f.t === 'sync'), this.label + ' sync', 8000, 20)
    return this.frames.slice(n).find((f) => f.t === 'sync').items
  }
  async ping() {
    const n = this.frames.length
    this.send({ t: 'ping' })
    await waitFor(() => this.frames.slice(n).some((f) => f.t === 'pong'), this.label + ' pong', 8000, 20)
    return this.frames.slice(n).find((f) => f.t === 'pong').v
  }
  async waitClosed(label, timeout = 10000) {
    await waitFor(() => !!this.closed, this.label + ' closed: ' + label, timeout, 50)
    return this.closed
  }
  close() { try { this.ws.close(1000) } catch {} }
}

/** Raw HTTP upgrade request: returns the handshake status (101 accepted, 403 refused origin...). */
export function handshake(url, origin) {
  const u = new URL(url)
  return new Promise((resolve) => {
    const req = http.request({
      host: u.hostname, port: u.port, path: u.pathname, method: 'GET',
      headers: {
        Connection: 'Upgrade', Upgrade: 'websocket', 'Sec-WebSocket-Version': '13',
        'Sec-WebSocket-Key': Buffer.from(crypto.getRandomValues(new Uint8Array(16))).toString('base64'),
        ...(origin ? { Origin: origin } : {}),
      },
      timeout: 5000,
    })
    req.on('upgrade', (res, socket) => { socket.destroy(); resolve(res.statusCode) })
    req.on('response', (res) => { res.resume(); resolve(res.statusCode) })
    req.on('error', () => resolve(0))
    req.on('timeout', () => { req.destroy(); resolve(0) })
    req.end()
  })
}

// ---------- state, metrics, logs ----------
const stateFile = () => '.local/' + SCHEMA + '-state.json'
export function loadState() { return existsSync(stateFile()) ? JSON.parse(readFileSync(stateFile(), 'utf8')) : {} }
export function remember(name, value) { writeFileSync(stateFile(), JSON.stringify({ ...loadState(), [name]: value })) }
const metricsFile = '.local/v09-metrics.json'
export function metric(name, value) {
  const all = existsSync(metricsFile) ? JSON.parse(readFileSync(metricsFile, 'utf8')) : {}
  all[name] = value
  writeFileSync(metricsFile, JSON.stringify(all, null, 2))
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

/** Service logs of this run (.local/v09-*.log|err) must hold no token, ticket or chat text. */
export function scanLogs(secrets) {
  const hits = []
  for (const file of readdirSync('.local').filter((f) => /^v09-.*\.(log|err)$/.test(f))) {
    const textOf = readFileSync('.local/' + file, 'utf8')
    if (textOf.includes(PRIVATE)) hits.push(file + ': chat text marker')
    if (/eyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}/.test(textOf)) hits.push(file + ': JWT')
    for (const s of secrets) if (s && textOf.includes(s)) hits.push(file + ': secret ' + s.slice(0, 4) + '…')
  }
  return hits
}
