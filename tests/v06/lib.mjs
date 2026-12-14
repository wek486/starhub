// Shared helpers for the V0.6 isolated acceptance. Only talks to the test ports and test schema.
import { execFileSync } from 'node:child_process'
import { createHash, createHmac } from 'node:crypto'
import assert from 'node:assert/strict'

export const env = process.env
assert.match(env.DB_USER ?? '', /^shv06[a-f0-9]{16}$/, 'Run through infra/test-v06.ps1')
export const PORTS = {
  coreA: 'http://127.0.0.1:8111',
  coreB: 'http://127.0.0.1:8112',
  coreC: 'http://127.0.0.1:8113',
  gateway: 'http://127.0.0.1:8081',
  marketing: 'http://127.0.0.1:8131',
  es: 'http://127.0.0.1:9201',
}
export const ALIAS = env.STARHUB_INDEX

export function sql(query) {
  return execFileSync(
    'mysql',
    ['--no-defaults', '--protocol=TCP', '-h127.0.0.1', '-P13306', '-u' + env.DB_USER, env.DB_USER,
      '--default-character-set=utf8mb4', '-N', '-B', '-e', query],
    { encoding: 'utf8', env: { ...env, MYSQL_PWD: env.DB_PASSWORD }, maxBuffer: 64 * 1024 * 1024 },
  ).trim()
}
export const sqlIds = (query) => (sql(query) || '').split(/\r?\n/).filter(Boolean)
/** Safe literal for any user text: hex bytes, so quotes, %, _ and * need no escaping. */
export const text = (s) => `CONVERT(0x${Buffer.from(s, 'utf8').toString('hex') || '00'} USING utf8mb4)`

export function redis(...args) {
  // The Windows Redis CLI expands {id} on its command line. stdin preserves the
  // exact cluster hash tag and the JSON quotes used by StringRedisTemplate.
  const input = args.map(value => JSON.stringify(String(value))).join(' ') + '\n'
  return execFileSync('redis-cli', ['-p', '16381', '--raw'], { input, encoding: 'utf8' }).trim()
}

export async function call(base, path, { token, method, body, headers = {} } = {}) {
  const h = { 'X-StarHub-Client': 'web', ...headers }
  if (body !== undefined) h['Content-Type'] = 'application/json'
  if (token) h.Authorization = 'Bearer ' + token
  const started = performance.now()
  const response = await fetch(base + path, {
    method: method ?? (body !== undefined ? 'POST' : 'GET'),
    headers: h,
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  const raw = await response.text()
  let json = null
  try { json = JSON.parse(raw) } catch {}
  return { status: response.status, body: json, data: json?.data, ms: performance.now() - started }
}

export async function internal(base, path, method = 'GET') {
  const response = await fetch(base + path, { method, headers: { 'X-Internal-Key': env.STARHUB_INTERNAL_KEY } })
  assert.equal(response.status, 200, 'internal ' + path)
  return response.json()
}

export async function login(base, n) {
  const r = await call(base, '/api/v1/auth/login', {
    body: { username: 'student' + n, password: env['STARHUB_STUDENT' + n], campusId: n === 2 ? 2 : 1, device: 'v06' },
  })
  assert.equal(r.status, 200, 'login student' + n)
  return r.data.accessToken
}

export async function waitFor(check, label, timeout = 20000) {
  const end = Date.now() + timeout
  while (Date.now() < end) {
    if (await check()) return
    await new Promise((r) => setTimeout(r, 250))
  }
  throw Error('Timed out: ' + label)
}

/** Mirrors SearchController.Criteria.digest and SearchCursor so the test can forge an expired cursor. */
export function forgeCursor(state, criteria) {
  const canonical = ['v1', criteria.q ?? '', String(criteria.categoryId ?? null), String(criteria.minPriceCent ?? null),
    String(criteria.maxPriceCent ?? null), criteria.sort].join('\u0000')
  const digest = createHash('sha256').update(canonical).digest('hex').slice(0, 32)
  const key = createHmac('sha256', env.STARHUB_INTERNAL_KEY).update('starhub-search-cursor-v1').digest()
  const payload = Buffer.from(JSON.stringify({ ...state, digest }))
  return payload.toString('base64url') + '.' + createHmac('sha256', key).update(payload).digest('base64url')
}

export const query = (criteria, cursor) => {
  const p = new URLSearchParams()
  for (const [k, v] of Object.entries(criteria)) if (v !== undefined && v !== null && v !== '') p.set(k, String(v))
  if (cursor) p.set('cursor', cursor)
  return '/api/v1/search/listings?' + p
}

/** Expected ids from MySQL using the same rules as the search filter. */
export function expected(campus, c) {
  const where = [`campus_id=${campus}`, "status='ON_SALE'"]
  if (c.categoryId) where.push(`category_id=${Number(c.categoryId)}`)
  if (c.minPriceCent !== undefined) where.push(`price_cent>=${Number(c.minPriceCent)}`)
  if (c.maxPriceCent !== undefined) where.push(`price_cent<=${Number(c.maxPriceCent)}`)
  if (c.q) where.push(`(LOCATE(${text(c.q)},title)>0 OR LOCATE(${text(c.q)},description)>0)`)
  const order = {
    latest: 'published_at DESC, id DESC',
    price_asc: 'price_cent ASC, id ASC',
    price_desc: 'price_cent DESC, id DESC',
    relevance: 'id',
  }[c.sort]
  return sqlIds(`SELECT id FROM listing WHERE ${where.join(' AND ')} ORDER BY ${order}`)
}

export async function pageAll(base, token, criteria, limitPages = 1000) {
  const ids = []
  const pages = []
  let cursor = null
  for (let n = 0; n < limitPages; n++) {
    const r = await call(base, query(criteria, cursor), { token })
    assert.equal(r.status, 200, JSON.stringify({ criteria, page: n, body: r.body }))
    assert.equal(r.data.degraded, false, 'search must not degrade during equivalence checks')
    ids.push(...r.data.items.map((i) => i.id))
    pages.push(r.data)
    cursor = r.data.nextCursor
    if (!cursor) return { ids, pages }
  }
  throw Error('Too many pages')
}

export function sameSequence(actual, wanted, label) {
  const dupes = actual.length - new Set(actual).size
  assert.equal(dupes, 0, label + ': duplicates')
  if (actual.length !== wanted.length || actual.some((id, i) => id !== wanted[i])) {
    const at = actual.findIndex((id, i) => id !== wanted[i])
    throw Error(`${label}: got ${actual.length}, expected ${wanted.length}, first difference at ${at} ` +
      `(${actual[at]} vs ${wanted[at]})`)
  }
}
