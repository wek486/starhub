// V0.11 errand acceptance (run by infra/test-v11.ps1). Talks only to the test ports (core 8117,
// gateway 8085) and the test schema shv11<hex16>. Modes: functional, grab, cap, reassign, race, ratelimit.
import { execFileSync } from 'node:child_process'
import assert from 'node:assert/strict'

const env = process.env
assert.match(env.DB_USER ?? '', /^shv11[a-f0-9]{16}$/, 'Run through infra/test-v11.ps1')
const SCHEMA = env.DB_USER
const core = 'http://127.0.0.1:8117'
const gw = 'http://127.0.0.1:8085'
const PICKUP_SECONDS = Number(env.V11_PICKUP_SECONDS || 4)
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const ok = (label) => console.log('  ✓ ' + label)

function sql(query) {
  return execFileSync('mysql', ['--no-defaults', '--protocol=TCP', '-h127.0.0.1', '-P13306', '-u' + SCHEMA, SCHEMA,
    '--default-character-set=utf8mb4', '-N', '-B', '-e', query],
  { encoding: 'utf8', env: { ...env, MYSQL_PWD: env.DB_PASSWORD } }).trim()
}
const num = (q) => Number(sql(q) || 0)

async function call(base, path, { token, method, body, headers = {} } = {}) {
  const h = { 'X-StarHub-Client': 'web', ...headers }
  if (body !== undefined) h['Content-Type'] = 'application/json'
  if (token) h.Authorization = 'Bearer ' + token
  const r = await fetch(base + path, {
    method: method ?? (body !== undefined ? 'POST' : 'GET'), headers: h,
    body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(20000),
  })
  const raw = await r.text()
  let json = null
  try { json = JSON.parse(raw) } catch {}
  return { status: r.status, data: json?.data, body: json, raw }
}

const sessions = new Map()
async function login(username, campusId, password) {
  if (sessions.has(username)) return sessions.get(username)
  for (let i = 0; i < 6; i++) {
    const r = await call(core, '/api/v1/auth/login', { body: { username, password, campusId, device: 'v11' } })
    if (r.status === 200) {
      const s = { token: r.data.accessToken, id: r.data.user.id, name: username }
      sessions.set(username, s)
      return s
    }
    await sleep(500)
  }
  throw Error('login failed ' + username)
}
const student = (n) => login('student' + n, n === 2 ? 2 : 1, env['STARHUB_STUDENT' + n])
const user = (id) => login('v11u' + id, 1, env.STARHUB_STUDENT1)
async function pool(items, concurrency, work) {
  const out = new Array(items.length)
  let next = 0
  await Promise.all(Array.from({ length: Math.min(concurrency, items.length) }, async () => {
    for (let i = next++; i < items.length; i = next++) out[i] = await work(items[i], i)
  }))
  return out
}
const key = () => crypto.randomUUID()
// Setup posts go straight to Core so the per-user posting limit at the gateway only meets the ratelimit mode.
const post = (s, form, k = key(), base = core) => call(base, '/api/v1/errands', { token: s.token, body: form, headers: { 'Idempotency-Key': k } })
const act = (s, id, action, body = {}, k = key()) =>
  call(gw, `/api/v1/errands/${id}/${action}`, { token: s.token, body, headers: { 'Idempotency-Key': k } })
const sample = (title = '帮取快递') => ({ title, pickup: '菜鸟驿站 3 号柜', dropoff: '北区 6 号楼楼下', note: '取件码 V11NOTE 尾号 0420', rewardCent: 500 })
const approve = (ids) => sql(`INSERT INTO errand_runner(user_id,campus_id,intro,state,created_at,updated_at)
  SELECT id,campus_id,'测试跑腿员','APPROVED',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3) FROM app_user WHERE id IN (${ids.join(',')})
  ON DUPLICATE KEY UPDATE state='APPROVED'`)
const internal = (path, body) => fetch(core + '/internal/admin/' + path, {
  method: body ? 'POST' : 'GET',
  headers: { 'X-Internal-Key': env.STARHUB_INTERNAL_KEY, 'X-Operator-Id': '1', 'Content-Type': 'application/json' },
  body: body ? JSON.stringify(body) : undefined,
}).then(async (r) => ({ status: r.status, data: (await r.json().catch(() => ({}))).data }))

async function functional() {
  console.log('== Qualification, posting, visibility, idempotency')
  const requester = await student(1)
  const runner = await user(200001)
  // Qualification: not a runner yet -> 403; apply -> PENDING; review through the internal admin API.
  const errand = await post(requester, sample(), key(), gw)
  assert.equal(errand.status, 201, errand.raw)
  assert.equal(errand.data.state, 'OPEN')
  assert.equal(errand.data.note, sample().note, 'requester sees the note')
  assert.equal((await act(runner, errand.data.id, 'grab', { epoch: 0 })).status, 403, 'unqualified grab')
  assert.equal((await call(gw, '/api/v1/me/runner', { token: runner.token, body: { intro: '短' } })).status, 400)
  const applied = await call(gw, '/api/v1/me/runner', { token: runner.token, body: { intro: '大二，下午课少，熟悉北区' } })
  assert.equal(applied.data.state, 'PENDING', applied.raw)
  const queue = await internal('runners?state=PENDING')
  assert.ok(queue.data.some((r) => r.userId === runner.id), 'pending queue lists the application')
  assert.equal((await internal(`runners/${runner.id}/review`, { approve: false, reason: '' })).status, 400, 'reject needs reason')
  assert.equal((await fetch(core + '/internal/admin/runners')).status, 403, 'internal API needs the key')
  assert.equal((await call(gw, '/internal/admin/runners', { token: runner.token })).status, 404, 'gateway does not route internal')
  assert.equal((await internal(`runners/${runner.id}/review`, { approve: true, reason: '' })).data.state, 'APPROVED')
  assert.equal((await internal(`runners/${runner.id}/review`, { approve: true, reason: '' })).status, 409, 'second approval conflicts')
  ok('unqualified grab 403, apply PENDING, internal review with key only, approve once')

  // Validation and idempotency.
  assert.equal((await post(requester, { ...sample(), rewardCent: 50 })).status, 400, 'reward too small')
  assert.equal((await post(requester, { ...sample(), title: '' })).status, 400, 'empty title')
  assert.equal((await call(gw, '/api/v1/errands', { token: requester.token, body: sample() })).status, 400, 'missing key')
  const k = key()
  const first = await post(requester, sample('重放测试'), k)
  const replay = await post(requester, sample('重放测试'), k)
  assert.equal(replay.data.id, first.data.id, 'same key returns the same errand')
  assert.equal((await post(requester, sample('换了内容'), k)).status, 409, 'same key, different body')
  ok('validation (reward, title, Idempotency-Key), replay returns the same errand, key reuse with new body 409')

  // Visibility: hall shows the campus, the note is for the parties only, other campus sees nothing.
  const viewer = await user(200002)
  const hall = await call(gw, '/api/v1/errands', { token: viewer.token })
  const seen = hall.data.find((e) => e.id === errand.data.id)
  assert.ok(seen, 'open errand in the hall')
  assert.equal(seen.note, '', 'note hidden from the hall')
  const other = await student(2)
  assert.equal((await call(gw, `/api/v1/errands/${errand.data.id}`, { token: other.token })).status, 404, 'other campus')
  assert.ok(!(await call(gw, '/api/v1/errands', { token: other.token })).data.some((e) => e.id === errand.data.id))
  assert.equal((await act(other, errand.data.id, 'grab', { epoch: 0 })).status, 404, 'other campus cannot grab')
  assert.equal((await act(requester, errand.data.id, 'grab', { epoch: 0 })).status, 403, 'own errand')

  // Full happy path with notices.
  const grabbed = await act(runner, errand.data.id, 'grab', { epoch: 0 })
  assert.equal(grabbed.status, 200, grabbed.raw)
  assert.equal(grabbed.data.epoch, 1)
  assert.equal(grabbed.data.note, sample().note, 'runner sees the note')
  assert.equal((await call(gw, `/api/v1/errands/${errand.data.id}`, { token: viewer.token })).status, 404, 'taken errand leaves the hall')
  assert.equal((await act(requester, errand.data.id, 'confirm')).status, 409, 'confirm before delivery')
  assert.equal((await act(runner, errand.data.id, 'pickup', { epoch: 1 })).data.state, 'PICKED_UP')
  assert.equal((await act(requester, errand.data.id, 'cancel')).status, 409, 'no cancel after pickup')
  assert.equal((await act(runner, errand.data.id, 'deliver', { epoch: 1 })).data.state, 'DELIVERED')
  assert.equal((await act(runner, errand.data.id, 'confirm', { epoch: 1 })).status, 403, 'runner cannot confirm')
  assert.equal((await act(requester, errand.data.id, 'confirm')).data.state, 'COMPLETED')
  const notices = await call(gw, '/api/v1/me/errand-notices', { token: requester.token })
  assert.deepEqual(notices.data.items.filter((n) => n.errandId === errand.data.id).map((n) => n.state).reverse(),
    ['ACCEPTED', 'PICKED_UP', 'DELIVERED'])
  const read = await call(gw, '/api/v1/me/errand-notices/read', { token: requester.token, body: { upTo: notices.data.items[0].id } })
  assert.equal(read.data.unread, 0)
  const runnerNotices = await call(gw, '/api/v1/me/errand-notices', { token: runner.token })
  assert.ok(runnerNotices.data.items.some((n) => n.errandId === errand.data.id && n.state === 'COMPLETED'))
  const states = sql(`SELECT GROUP_CONCAT(to_state ORDER BY id) FROM errand_log WHERE errand_id=${errand.data.id}`)
  assert.equal(states, 'OPEN,ACCEPTED,PICKED_UP,DELIVERED,COMPLETED')
  ok('hall hides note, other campus 404, grab -> pickup -> deliver -> confirm, role checks, notices and read cursor, audit log')

  // Cancel while accepted notifies the runner; release puts it back with a new epoch.
  const c = await post(requester, sample('取消测试'))
  await act(runner, c.data.id, 'grab', { epoch: 0 })
  assert.equal((await act(requester, c.data.id, 'cancel', { reason: '自己去拿了' })).data.state, 'CANCELLED')
  assert.equal((await act(runner, c.data.id, 'pickup', { epoch: 1 })).status, 409)
  const r = await post(requester, sample('放弃测试'))
  await act(runner, r.data.id, 'grab', { epoch: 0 })
  const released = await act(runner, r.data.id, 'release', { epoch: 1 })
  assert.equal(released.status, 200, released.raw)
  const after = await call(gw, `/api/v1/errands/${r.data.id}`, { token: viewer.token })
  assert.equal(after.data.state, 'OPEN')
  assert.equal(after.data.epoch, 2)
  assert.equal(after.data.runnerId, null)
  ok('requester cancel while accepted (runner fenced), runner release returns it to the hall with epoch 2')
}

async function grab() {
  console.log('== 50 approved runners grab one errand at the same moment through the gateway')
  const requester = await student(1)
  const ids = Array.from({ length: 50 }, (_, i) => 200101 + i)
  approve(ids)
  const runners = await pool(ids, 10, (id) => user(id))
  for (let round = 1; round <= 3; round++) {
    const errand = await post(requester, sample('抢单 ' + round))
    const results = await Promise.all(runners.map((s) => act(s, errand.data.id, 'grab', { epoch: 0 })))
    const codes = results.map((r) => r.status)
    const winners = results.filter((r) => r.status === 200)
    assert.equal(winners.length, 1, 'exactly one winner: ' + JSON.stringify(codes.reduce((m, c) => ({ ...m, [c]: (m[c] || 0) + 1 }), {})))
    assert.equal(codes.filter((c) => c === 409).length, 49, 'everyone else 409')
    const row = sql(`SELECT CONCAT(state,'/',runner_id,'/',epoch) FROM errand_task WHERE id=${errand.data.id}`)
    assert.equal(row, `ACCEPTED/${winners[0].data.runnerId}/1`)
    assert.equal(num(`SELECT COUNT(*) FROM errand_log WHERE errand_id=${errand.data.id} AND to_state='ACCEPTED'`), 1)
    assert.equal(num(`SELECT COUNT(*) FROM errand_notice WHERE errand_id=${errand.data.id} AND state='ACCEPTED'`), 1)
    // Clean up: the winner releases so the cap check below starts from zero.
    await act(runners.find((s) => s.id === winners[0].data.runnerId), errand.data.id, 'release', { epoch: 1 })
  }
  ok('3 rounds x 50 concurrent grabs: 1 x 200 + 49 x 409 each, DB runner/epoch/log/notice match the winner')
}

async function cap() {
  console.log('== One runner cannot hold more than 2 active errands, also under concurrency')
  const requester = await student(1)
  const runner = await user(200201)
  approve([runner.id])
  const errands = await pool([1, 2, 3, 4, 5, 6], 6, (i) => post(requester, sample('并发上限 ' + i)))
  const results = await Promise.all(errands.map((e) => act(runner, e.data.id, 'grab', { epoch: 0 })))
  assert.equal(results.filter((r) => r.status === 200).length, 2, results.map((r) => r.status).join(','))
  assert.equal(num(`SELECT COUNT(*) FROM errand_task WHERE runner_id=${runner.id} AND state IN ('ACCEPTED','PICKED_UP')`), 2)
  ok('6 concurrent grabs by one runner: exactly 2 succeed, DB shows 2 active')
}

async function reassign() {
  console.log(`== Pickup timeout (${PICKUP_SECONDS}s): errand goes back to the hall, the old runner is fenced`)
  const requester = await student(1)
  const slow = await user(200301)
  const next = await user(200302)
  approve([slow.id, next.id])
  const e = await post(requester, sample('超时重派'))
  const k = key()
  const g = await act(slow, e.data.id, 'grab', { epoch: 0 }, k)
  assert.equal(g.data.epoch, 1)
  const start = Date.now()
  let row
  while (Date.now() - start < 30000) {
    row = sql(`SELECT CONCAT(state,'/',IFNULL(runner_id,'-'),'/',epoch,'/',reassigned) FROM errand_task WHERE id=${e.data.id}`)
    if (row.startsWith('OPEN')) break
    await sleep(200)
  }
  assert.equal(row, 'OPEN/-/2/1', 'reassigned after the pickup deadline')
  const stale = await act(slow, e.data.id, 'pickup', { epoch: 1 })
  assert.equal(stale.status, 409, 'old runner fenced: ' + stale.raw)
  // A replay of the original grab request returns its stored result and changes nothing.
  const replay = await act(slow, e.data.id, 'grab', { epoch: 0 }, k)
  assert.equal(replay.data.epoch, 1)
  assert.equal(sql(`SELECT epoch FROM errand_task WHERE id=${e.data.id}`), '2')
  const notices = (await call(gw, '/api/v1/me/errand-notices', { token: slow.token })).data.items
  assert.ok(notices.some((n) => n.errandId === e.data.id && n.state === 'OPEN'), 'old runner told')
  const reqNotices = (await call(gw, '/api/v1/me/errand-notices', { token: requester.token })).data.items
  assert.ok(reqNotices.some((n) => n.errandId === e.data.id && n.state === 'OPEN'), 'requester told')
  // New runner takes it with epoch 2; the slow runner grabbing again gets a new epoch, the old one stays dead.
  assert.equal((await act(next, e.data.id, 'grab', { epoch: 1 })).status, 409, 'stale epoch from the hall')
  const g2 = await act(next, e.data.id, 'grab', { epoch: 2 })
  assert.equal(g2.data.epoch, 3)
  assert.equal((await act(slow, e.data.id, 'pickup', { epoch: 1 })).status, 409)
  assert.equal((await act(next, e.data.id, 'pickup', { epoch: 3 })).data.state, 'PICKED_UP')
  assert.equal((await act(next, e.data.id, 'deliver', { epoch: 3 })).data.state, 'DELIVERED')
  assert.equal((await act(requester, e.data.id, 'confirm')).data.state, 'COMPLETED')
  const log = sql(`SELECT GROUP_CONCAT(CONCAT(to_state,':',epoch,':',IFNULL(operator_id,'job')) ORDER BY id) FROM errand_log WHERE errand_id=${e.data.id}`)
  assert.match(log, /^OPEN:0:\d+,ACCEPTED:1:\d+,OPEN:2:job,ACCEPTED:3:\d+,PICKED_UP:3:\d+,DELIVERED:3:\d+,COMPLETED:3:\d+$/, log)
  ok('timeout reassign (epoch 1 -> 2, reassigned=1), old runner 409, replay unchanged, new runner finishes with epoch 3')
}

async function race() {
  console.log('== Pickup racing the timeout job at the deadline: never both')
  const requester = await student(1)
  const runners = await pool(Array.from({ length: 12 }, (_, i) => 200401 + i), 6, (id) => user(id))
  approve(runners.map((r) => r.id))
  const errands = []
  for (const [i, r] of runners.entries()) {
    const e = await post(requester, sample('竞态 ' + i))
    await act(r, e.data.id, 'grab', { epoch: 0 })
    errands.push({ id: e.data.id, r, at: Date.now() })
  }
  // Fire each pickup at a different offset around its own deadline (-600 ms ... +720 ms).
  const outcomes = await Promise.all(errands.map(async ({ id, r, at }, i) => {
    await sleep(Math.max(0, at + PICKUP_SECONDS * 1000 - 600 + i * 120 - Date.now()))
    return (await act(r, id, 'pickup', { epoch: 1 })).status
  }))
  await sleep(3000)
  let picked = 0, back = 0
  for (const [i, { id }] of errands.entries()) {
    const row = sql(`SELECT CONCAT(state,'/',epoch) FROM errand_task WHERE id=${id}`)
    if (outcomes[i] === 200) { assert.equal(row, 'PICKED_UP/1', `errand ${id}`); picked++ }
    else { assert.equal(outcomes[i], 409); assert.equal(row, 'OPEN/2', `errand ${id}`); back++ }
  }
  assert.equal(num(`SELECT COUNT(*) FROM errand_task WHERE state='PICKED_UP' AND epoch<>1`), 0)
  ok(`12 pickups around the deadline: ${picked} picked up with epoch 1, ${back} reassigned with epoch 2, none both`)
}

async function ratelimit() {
  console.log('== Gateway limits errand posting per user')
  const s = await user(200501)
  const codes = []
  for (let i = 0; i < 12; i++) codes.push((await post(s, sample('限流 ' + i), key(), gw)).status)
  assert.ok(codes.filter((c) => c === 429).length >= 4, codes.join(','))
  ok(`12 rapid posts by one user: ${codes.filter((c) => c === 201).length} created, ${codes.filter((c) => c === 429).length} x 429`)
}

const modes = { functional, grab, cap, reassign, race, ratelimit }
const mode = process.argv[2]
if (!modes[mode]) throw Error('unknown mode ' + mode)
await modes[mode]()
process.exit(0)
