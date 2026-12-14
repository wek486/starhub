// V0.7 functional and fault-injection checks. Called by infra/test-v07.ps1 with one phase:
//   node tests/v07/claim-check.mjs functional
//   node tests/v07/claim-check.mjs fault-start --name backlog --stock 20 --users 30 --via a [--expect-backlog]
//   node tests/v07/claim-check.mjs fault-converge --name backlog
// Every assertion failure exits non-zero; diagnostics are printed as JSON.
import assert from 'node:assert/strict'
import {
  PORTS, admin, call, campaign, claim, converge, key, ledger, loadState, num, pool, queueDepth, redis,
  saveState, sleep, sql, student, testUser, waitFor, warm,
} from './lib.mjs'

const arg = (name, fallback) => {
  const i = process.argv.indexOf('--' + name)
  return i > 0 ? process.argv[i + 1] : fallback
}
const flag = (name) => process.argv.includes('--' + name)
const phase = process.argv[2]
const G = PORTS.gateway
const ok = (label) => console.log('  ✓ ' + label)

async function settle(token, requestId, timeout = 30000) {
  let last
  await waitFor(async () => {
    last = await call(G, '/api/v1/marketing/claims/' + requestId, { token })
    return (last.status === 200 && ['SUCCEEDED', 'FAILED'].includes(last.data.state)) || last.body
  }, 'result ' + requestId, timeout)
  return last.data
}

async function functional() {
  const [one, two, three] = [await student(1), await student(2), await student(3)]

  // Administrator commands: validation, draft edit, concurrent warm-up, edit after warm-up.
  const bad = await admin(PORTS.a, '/campaigns', { method: 'POST', body: { shopId: 1, title: 'x', startAt: 'now', endAt: 'later', voucherExpiresAt: 'x', total: -1 } })
  assert.equal(bad.status, 400)
  const noOperator = await call(PORTS.a, '/internal/marketing/campaigns', { headers: { 'X-Internal-Key': process.env.STARHUB_INTERNAL_KEY } })
  assert.equal(noOperator.status, 403)
  const viaGateway = await call(G, '/internal/marketing/campaigns', { headers: { 'X-Internal-Key': process.env.STARHUB_INTERNAL_KEY, 'X-Operator-Id': '1' } })
  assert.notEqual(viaGateway.status, 200, 'gateway must not expose /internal')
  const draft = await campaign(PORTS.a, { total: 5 })
  assert.equal(draft.state, 'DRAFT')
  const edited = await admin(PORTS.a, '/campaigns/' + draft.id, { method: 'PUT', body: { ...draft, total: 3, version: draft.version } })
  assert.equal(edited.status, 200)
  assert.equal(edited.data.total, 3)
  const stale = await admin(PORTS.a, '/campaigns/' + draft.id, { method: 'PUT', body: { ...draft, total: 4, version: draft.version } })
  assert.equal(stale.status, 409, 'stale version')
  const hidden = await call(G, '/api/v1/marketing/campaigns/' + draft.id, { token: one })
  assert.equal(hidden.status, 404, 'drafts are invisible to students')
  const warms = await Promise.all(Array.from({ length: 12 }, (_, i) =>
    admin(i % 2 ? PORTS.b : PORTS.a, `/campaigns/${draft.id}/warmup`, { method: 'POST', body: {} })))
  for (const w of warms) assert.equal(w.status, 200, JSON.stringify(w.body))
  assert.equal(redis('GET', key(draft.id, 'stock')), '3')
  assert.equal(sql(`SELECT state FROM campaign WHERE id=${draft.id}`) === 'READY' || sql(`SELECT state FROM campaign WHERE id=${draft.id}`) === 'LIVE', true)
  const locked = await admin(PORTS.a, '/campaigns/' + draft.id, { method: 'PUT', body: { ...draft, total: 9, version: edited.data.version } })
  assert.equal(locked.status, 409, 'warmed campaigns cannot be edited')
  ok('validation, draft edit, 12 concurrent warm-ups on two instances, no edit after warm-up')

  // Identity and campus isolation.
  assert.equal((await call(G, '/api/v1/marketing/campaigns')).status, 401)
  const forged = await call(G, '/api/v1/marketing/campaigns', { headers: { 'X-User-Id': '1', 'X-Demo-User': '1' } })
  assert.equal(forged.status, 401)
  const foreignDetail = await call(G, '/api/v1/marketing/campaigns/' + draft.id, { token: two })
  assert.equal(foreignDetail.status, 404)
  const foreignClaim = await claim(G, draft.id, two, 'foreign-' + crypto.randomUUID())
  assert.equal(foreignClaim.status, 404)
  const list2 = await call(G, '/api/v1/marketing/campaigns', { token: two })
  assert.ok(!list2.data.items.some((c) => c.id === String(draft.id)), 'other campus list')
  const noHeader = await call(G, claimPath(draft.id), { method: 'POST', token: one, headers: { 'X-StarHub-Client': '', 'Idempotency-Key': 'k-' + crypto.randomUUID() } })
  assert.equal(noHeader.status, 403)
  ok('401 without token, forged identity headers ignored, cross-campus 404, X-StarHub-Client required')

  // Same user: same key in parallel, then different keys in parallel.
  const k = 'same-' + crypto.randomUUID()
  const same = await Promise.all(Array.from({ length: 10 }, () => claim(G, draft.id, one, k)))
  const ids = new Set(same.map((r) => r.data?.requestId ?? r.data?.claim?.requestId))
  assert.equal(ids.size, 1, 'same key returns one request id ' + JSON.stringify(same.map((r) => r.status)))
  const [requestId] = ids
  assert.ok(same.every((r) => [200, 202].includes(r.status)), 'same key never conflicts')
  const others = await Promise.all(Array.from({ length: 10 }, () => claim(G, draft.id, one, 'other-' + crypto.randomUUID())))
  assert.ok(others.every((r) => r.status === 409 && r.data.reason === 'ALREADY_CLAIMED' && r.data.claim.requestId === requestId),
    JSON.stringify(others.map((r) => r.body)))
  assert.equal(redis('GET', key(draft.id, 'stock')), '2', 'one place per user')
  const second = await campaign(PORTS.a, { total: 2 })
  await warm(PORTS.a, second.id)
  const reused = await claim(G, second.id, one, k)
  assert.equal(reused.status, 409)
  assert.equal(reused.data.reason, 'KEY_REUSED')
  ok('10 parallel same-key retries → one id; 10 parallel new keys → ALREADY_CLAIMED; key bound to its campaign')

  // Result ownership and persistence.
  const peek = await call(G, '/api/v1/marketing/claims/' + requestId, { token: three })
  assert.equal(peek.status, 404, 'another student cannot read the result')
  const done = await settle(one, requestId)
  assert.equal(done.state, 'SUCCEEDED')
  // V0.8 masks the code in results and lists (the usable code has its own owner-only endpoint).
  assert.match(done.voucher.code, /^([A-Z2-9]{12}|[A-Z2-9]{2}•{8}[A-Z2-9]{2})$/)
  const mine = await call(G, '/api/v1/marketing/me/vouchers', { token: one })
  assert.ok(mine.data.some((v) => v.code === done.voucher.code))
  const detail = await call(G, '/api/v1/marketing/campaigns/' + draft.id, { token: one })
  assert.equal(detail.data.campaign.mine.state, 'SUCCEEDED', 'result found again from the campaign page')
  const retry = await claim(G, draft.id, one, k)
  assert.equal(retry.status, 200, 'same key after success returns the terminal result')
  assert.equal(retry.data.state, 'SUCCEEDED')
  const relog = await student(1)
  assert.equal((await call(G, '/api/v1/marketing/claims/' + requestId, { token: relog })).data.state, 'SUCCEEDED')
  ok('owner-only result, voucher listed, found again after a new login')

  // Logged-out session.
  await call(G, '/api/v1/auth/logout', { method: 'POST', token: relog })
  assert.equal((await call(G, '/api/v1/marketing/campaigns', { token: relog })).status, 401)
  ok('a logged-out session is refused')

  // Time boundaries: not started, then started; ended.
  const soon = await campaign(PORTS.a, { total: 3, startIn: 4000, length: 60_000 })
  await warm(PORTS.a, soon.id)
  const early = await claim(G, soon.id, three, 'early-' + crypto.randomUUID())
  assert.equal(early.status, 409)
  assert.equal(early.data.reason, 'NOT_STARTED')
  await sleep(4500)
  const started = await claim(G, soon.id, three, 'start-' + crypto.randomUUID())
  assert.equal(started.status, 202, JSON.stringify(started.body))
  const brief = await campaign(PORTS.a, { total: 3, startIn: -1000, length: 4000 })
  await warm(PORTS.a, brief.id)
  await sleep(3500)
  const late = await claim(G, brief.id, three, 'late-' + crypto.randomUUID())
  assert.equal(late.status, 409)
  assert.equal(late.data.reason, 'ENDED')
  await waitFor(() => sql(`SELECT state FROM campaign WHERE id=${brief.id}`) === 'ENDED', 'ENDED state', 10000)
  await waitFor(() => sql(`SELECT state FROM campaign WHERE id=${soon.id}`) === 'LIVE', 'LIVE state', 10000)
  ok('NOT_STARTED before start, accepted after start, ENDED after end; DB states follow the clock')

  // Sold out.
  const tiny = await campaign(PORTS.a, { total: 1 })
  await warm(PORTS.a, tiny.id)
  assert.equal((await claim(G, tiny.id, one, 'tiny-' + crypto.randomUUID())).status, 202)
  const sold = await claim(G, tiny.id, three, 'tiny-' + crypto.randomUUID())
  assert.equal(sold.status, 409)
  assert.equal(sold.data.reason, 'SOLD_OUT')
  ok('SOLD_OUT is a separate refusal')

  // Redis key loss: pause, diagnose, safe rebuild, resume.
  const lost = await campaign(PORTS.a, { total: 4 })
  await warm(PORTS.a, lost.id)
  const winner = await claim(G, lost.id, one, 'lost-' + crypto.randomUUID())
  assert.equal(winner.status, 202)
  await settle(one, winner.data.requestId)
  redis('DEL', key(lost.id, 'stock'))
  const broken = await claim(G, lost.id, three, 'lost-' + crypto.randomUUID())
  assert.equal(broken.status, 503)
  assert.equal(broken.data.reason, 'UNAVAILABLE')
  await waitFor(() => sql(`SELECT IFNULL(paused_reason,'') FROM campaign WHERE id=${lost.id}`) !== '', 'pause recorded', 5000)
  const diag = await admin(PORTS.a, `/campaigns/${lost.id}/diagnostics`)
  assert.ok(diag.data.problems.includes('STOCK_MISSING'), JSON.stringify(diag.data.problems))
  const rewarm = await admin(PORTS.a, `/campaigns/${lost.id}/warmup`, { method: 'POST', body: {} })
  assert.equal(rewarm.status, 409, 'warm-up must not recreate a lost counter')
  // V0.8 requires a reason for resume and rebuild (400 without one); with it the checks still refuse.
  const early2 = await admin(PORTS.a, `/campaigns/${lost.id}/resume`, { method: 'POST', body: { reason: 'V0.7 回归：提前恢复' } })
  assert.equal(early2.status, 409, 'cannot resume without keys')
  await admin(PORTS.a, `/campaigns/${lost.id}/pause`, { method: 'POST', body: { reason: 'REDIS_KEYS_MISSING' } })
  const rebuilt = await admin(PORTS.a, `/campaigns/${lost.id}/rebuild`, { method: 'POST', body: { reason: 'V0.7 回归：安全恢复' } })
  assert.equal(rebuilt.status, 200, JSON.stringify(rebuilt.body))
  assert.equal(redis('GET', key(lost.id, 'stock')), '3')
  const stillPaused = await claim(G, lost.id, three, 'lost-' + crypto.randomUUID())
  assert.equal(stillPaused.status, 503, 'rebuild stays paused until resumed')
  assert.equal((await admin(PORTS.a, `/campaigns/${lost.id}/resume`, { method: 'POST', body: { reason: 'V0.7 回归：恢复' } })).status, 200)
  const again = await claim(G, lost.id, one, 'lost-' + crypto.randomUUID())
  assert.equal(again.data.reason, 'ALREADY_CLAIMED', 'holders survive the rebuild')
  const after = await claim(G, lost.id, three, 'lost-' + crypto.randomUUID())
  assert.equal(after.status, 202)
  await settle(three, after.data.requestId)
  const clean = await admin(PORTS.a, `/campaigns/${lost.id}/diagnostics`)
  assert.deepEqual(clean.data.problems, [])
  assert.equal(Number(redis('GET', key(lost.id, 'stock'))), num(`SELECT remaining FROM campaign WHERE id=${lost.id}`))
  ok('missing stock key → 503 and pause → diagnostics → no blind warm-up → rebuild → resume, holders kept')
  for (const t of [one, two, three]) await call(G, '/api/v1/auth/logout', { method: 'POST', token: t })
}

const claimPath = (id) => `/api/v1/marketing/campaigns/${id}/claims`

/** Creates a campaign and lets `users` distinct test users claim once through one instance. */
async function faultStart() {
  const name = arg('name')
  const stock = Number(arg('stock', 20)), users = Number(arg('users', 30))
  const base = arg('via', 'a') === 'b' ? PORTS.b : PORTS.a
  const c = await campaign(base, { total: stock, title: 'fault ' + name })
  await warm(base, c.id)
  const ids = Array.from({ length: users }, (_, i) => 100001 + i)
  const tokens = await pool(ids, 8, (id) => testUser(id))
  const results = await pool(tokens, 16, (t) => claim(base, c.id, t, 'f-' + crypto.randomUUID()))
  const accepted = results.filter((r) => r.status === 202).length
  const soldOut = results.filter((r) => r.data?.reason === 'SOLD_OUT').length
  assert.equal(accepted, Math.min(stock, users), JSON.stringify(results.map((r) => r.status)))
  assert.equal(accepted + soldOut, users)
  if (flag('expect-backlog')) {
    await waitFor(() => queueDepth().ready === accepted || queueDepth(), 'backlog in RabbitMQ', 20000)
    await sleep(1500)
    assert.equal(num(`SELECT COUNT(*) FROM voucher WHERE campaign_id=${c.id}`), 0, 'consumer is paused')
    for (const r of results.filter((x) => x.status === 202).slice(0, 3)) {
      const state = await call(base, '/api/v1/marketing/claims/' + r.data.requestId, { token: tokens[results.indexOf(r)] })
      assert.equal(state.data.state, 'PROCESSING', 'a queued request is shown as processing, never as success')
    }
    ok(`backlog: ${accepted} accepted, all waiting in RabbitMQ, 0 vouchers, results show PROCESSING`)
  } else ok(`${name}: ${accepted} accepted through ${base}`)
  const state = loadState()
  state[name] = { id: c.id, accepted }
  saveState(state)
}

async function faultConverge() {
  const name = arg('name')
  const { id, accepted } = loadState()[name]
  const ms = await converge(id, accepted, 120000)
  const l = ledger(id)
  console.log(JSON.stringify({ name, convergeMs: ms, ...l }))
  assert.equal(l.vouchers, accepted)
  assert.equal(l.holders, accepted)
  assert.equal(l.duplicateHolders, 0)
  assert.equal(l.duplicateRequests, 0)
  assert.equal(l.oversold, 0)
  assert.equal(l.unresolved, 0)
  assert.equal(l.successEvents, accepted, 'exactly one success event per issued voucher')
  assert.equal(l.redisStock, l.remaining, 'Redis and MySQL stock agree')
  assert.equal(l.streamPending, 0)
  ok(`${name}: converged in ${ms} ms, ${l.vouchers} vouchers, ${l.holders} holders, no duplicates`)
}

try {
  if (phase === 'functional') await functional()
  else if (phase === 'fault-start') await faultStart()
  else if (phase === 'fault-converge') await faultConverge()
  else throw Error('Unknown phase ' + phase)
} catch (error) {
  console.error(error)
  process.exit(1)
}
