// V0.8 message-reliability faults and Redis-loss recovery. infra/test-v08.ps1 restarts the marketing
// instances with the needed flags between phases:
//   fault-start --name N --stock S --users U --via a|b [--expect-backlog] [--expect-stalled]
//   fault-converge --name N
//   lost-start / lost-finish      Redis lost before the relay forwarded the requests
//   queued-start / queued-finish  Redis lost after forwarding: rebuild refused until the queue drained
//   reconcile-all                 every warmed test campaign reconciles without BLOCKING/ERROR
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { writeFileSync } from 'node:fs'
import {
  PORTS, admin, call, campaign, claim, converge, env, ledger, loadState, loseRedis, num, ok, pool, queueDepth, reconcile,
  redis, remember, settle, sleep, sql, testUser, waitFor, warm,
} from './lib.mjs'

const arg = (name, fallback) => {
  const i = process.argv.indexOf('--' + name)
  return i > 0 ? process.argv[i + 1] : fallback
}
const flag = (name) => process.argv.includes('--' + name)
const phase = process.argv[2]
const G = PORTS.gateway
const uuid = () => crypto.randomUUID()

async function claimMany(base, id, users, firstUser = 100001) {
  const ids = Array.from({ length: users }, (_, i) => firstUser + i)
  const tokens = await pool(ids, 8, (u) => testUser(u))
  const results = await pool(tokens, 16, (t) => claim(base, id, t, 'f-' + uuid()))
  return { tokens, results }
}

async function faultStart() {
  const name = arg('name')
  const stock = Number(arg('stock', 20)), users = Number(arg('users', 30))
  const base = arg('via', 'a') === 'b' ? PORTS.b : PORTS.a
  const c = await campaign(base, { total: stock, title: 'fault ' + name })
  await warm(base, c.id)
  const { tokens, results } = await claimMany(base, c.id, users)
  const accepted = results.filter((r) => r.status === 202).length
  const soldOut = results.filter((r) => r.data?.reason === 'SOLD_OUT').length
  assert.equal(accepted, Math.min(stock, users), JSON.stringify(results.map((r) => r.status)))
  assert.equal(accepted + soldOut, users)
  if (flag('expect-backlog')) {
    await waitFor(() => queueDepth().ready >= accepted || queueDepth(), 'backlog in RabbitMQ', 20000)
    await sleep(1500)
    assert.equal(num(`SELECT COUNT(*) FROM voucher WHERE campaign_id=${c.id}`), 0, 'consumer is paused')
    const first = results.findIndex((r) => r.status === 202)
    const state = await call(base, '/api/v1/marketing/claims/' + results[first].data.requestId, { token: tokens[first] })
    assert.equal(state.data.state, 'PROCESSING', 'a queued request is shown as processing, never as success')
    ok(`backlog: ${accepted} accepted, waiting in RabbitMQ, 0 vouchers, results PROCESSING`)
  } else if (flag('expect-stalled')) {
    // RabbitMQ is unreachable for this vhost: admission continues in Redis, nothing is issued yet.
    await sleep(4000)
    const l = ledger(c.id)
    assert.ok(l.vouchers < accepted, `issued ${l.vouchers} of ${accepted} while the broker connection is cut`)
    ok(`connection interrupted: ${accepted} accepted (202), ${l.vouchers} issued, ${l.streamLength} in the Stream`)
  } else ok(`${name}: ${accepted} accepted through ${base}`)
  remember(name, { id: c.id, accepted })
}

/** An instance that is up: after the relay fault instance a has halted and only b serves. */
const alive = async () => (await call(PORTS.a, '/api/v1/marketing/health', { timeout: 3000 })).status === 200 ? PORTS.a : PORTS.b

async function faultConverge() {
  const name = arg('name')
  const { id, accepted } = loadState()[name]
  const ms = await converge(id, accepted, 180000)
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
  const rec = await reconcile(await alive(), id)
  assert.ok(rec.ok, JSON.stringify(rec.problems))
  ok(`${name}: converged in ${ms} ms, ${l.vouchers} vouchers, no duplicates, reconcile ok`)
}

/** Waits for the pause the claim path records after it finds the keys missing. */
async function brokenAndPaused(id, token) {
  const broken = await claim(G, id, token, 'broken-' + uuid())
  assert.equal(broken.status, 503, JSON.stringify(broken.body))
  assert.equal(broken.data.reason, 'UNAVAILABLE')
  await waitFor(() => sql(`SELECT IFNULL(paused_reason,'') FROM campaign WHERE id=${id}`) !== '', 'pause recorded', 10000)
}
const preflight = async (id, op) => (await admin(PORTS.a, `/campaigns/${id}/preflight?op=${op}`)).data
const failing = (p) => p.checks.filter((c) => !c.ok).map((c) => c.name)

// --- Redis lost before the relay forwarded the accepted requests (instances run without relay).
async function lostStart() {
  const c = await campaign(PORTS.a, { total: 10, title: 'Redis 丢失（转发前）' })
  await warm(PORTS.a, c.id)
  const { results } = await claimMany(G, c.id, 4, 100201)
  assert.ok(results.every((r) => r.status === 202))
  await sleep(1500)
  assert.equal(num(`SELECT COUNT(*) FROM claim_request WHERE campaign_id=${c.id}`), 0, 'nothing forwarded yet')
  const removed = loseRedis(c.id)
  assert.ok(removed >= 3, 'keys removed ' + removed)
  const outsider = await testUser(100299)
  await brokenAndPaused(c.id, outsider)
  remember('lost', { id: c.id, requests: results.map((r) => r.data.requestId) })
  ok(`4 accepted only in Redis, then Redis lost (${removed} keys): new claims 503 UNAVAILABLE, campaign paused`)
}

async function lostFinish() {
  const { id, requests } = loadState().lost
  const blockedResume = await admin(PORTS.a, `/campaigns/${id}/resume`, { method: 'POST', body: { reason: '提前恢复' } })
  assert.equal(blockedResume.status, 409, 'resume refused while keys are missing')
  const noReason = await admin(PORTS.a, `/campaigns/${id}/rebuild`, { method: 'POST', body: {} })
  assert.equal(noReason.status, 400, 'a reason is required')
  const before = await preflight(id, 'rebuild')
  assert.ok(before.allowed, 'rebuild preflight: ' + JSON.stringify(failing(before)))
  const rebuilt = await admin(PORTS.a, `/campaigns/${id}/rebuild`, { method: 'POST', body: { reason: '验收：Redis 丢失后重建' } })
  assert.equal(rebuilt.status, 200, JSON.stringify(rebuilt.body))
  assert.equal(num(`SELECT epoch FROM campaign WHERE id=${id}`), 2, 'epoch advanced')
  assert.ok(sql(`SELECT IFNULL(paused_reason,'') FROM campaign WHERE id=${id}`) !== '', 'stays paused after rebuild')
  // The lost requests never reached MySQL: no place was taken for them; the client sees 404 and retries.
  const users = Array.from({ length: 4 }, (_, i) => 100201 + i)
  const tokens = await pool(users, 4, (u) => testUser(u))
  for (let i = 0; i < 4; i++) {
    const r = await call(G, '/api/v1/marketing/claims/' + requests[i], { token: tokens[i] })
    assert.equal(r.status, 404, 'lost request is unknown: ' + JSON.stringify(r.body))
  }
  const paused = await claim(G, id, tokens[0], 'paused-' + uuid())
  assert.equal(paused.status, 503, 'still paused')
  const resume = await preflight(id, 'resume')
  assert.ok(resume.allowed, 'resume preflight: ' + JSON.stringify(failing(resume)))
  assert.equal((await admin(PORTS.a, `/campaigns/${id}/resume`, { method: 'POST', body: { reason: '验收：检查通过后恢复' } })).status, 200)
  for (let i = 0; i < 4; i++) {
    const again = await claim(G, id, tokens[i], 'again-' + uuid())
    assert.equal(again.status, 202, JSON.stringify(again.body))
    assert.equal((await settle(G, tokens[i], again.data.requestId)).state, 'SUCCEEDED')
  }
  const l = ledger(id)
  assert.equal(l.vouchers, 4)
  assert.equal(l.remaining, 6)
  assert.equal(l.redisStock, 6)
  const ops = (await admin(PORTS.a, `/ops?campaignId=${id}`)).data.map((o) => o.action)
  assert.ok(ops.includes('REBUILD') && ops.includes('RESUME'), JSON.stringify(ops))
  assert.ok((await reconcile(PORTS.a, id)).ok)
  ok('reason required, rebuild → epoch 2 and still paused; lost requests 404, re-claimed with new keys after resume; ops logged')
}

// --- Redis lost after the relay forwarded to RabbitMQ (instances run without workers).
async function queuedStart() {
  const c = await campaign(PORTS.a, { total: 10, title: 'Redis 丢失（转发后）' })
  await warm(PORTS.a, c.id)
  const { results } = await claimMany(G, c.id, 4, 100211)
  assert.ok(results.every((r) => r.status === 202))
  await waitFor(() => queueDepth().ready >= 4 || queueDepth(), 'messages in RabbitMQ', 20000)
  loseRedis(c.id)
  await brokenAndPaused(c.id, await testUser(100298))
  const blocked = await preflight(c.id, 'rebuild')
  assert.equal(blocked.allowed, false)
  assert.ok(failing(blocked).includes('QUEUE_READY_ZERO'), JSON.stringify(failing(blocked)))
  const refused = await admin(PORTS.a, `/campaigns/${c.id}/rebuild`, { method: 'POST', body: { reason: '验收：积压时重建' } })
  assert.equal(refused.status, 409, 'rebuild refused while messages wait: ' + JSON.stringify(refused.body))
  assert.equal(num(`SELECT epoch FROM campaign WHERE id=${c.id}`), 1)
  remember('queued', { id: c.id, requests: results.map((r) => r.data.requestId) })
  ok(`4 forwarded, Redis lost: preflight blocked on ${failing(blocked).join(', ')}; rebuild 409, epoch unchanged`)
}

async function queuedFinish() {
  const { id, requests } = loadState().queued
  await waitFor(() => num(`SELECT COUNT(*) FROM claim_request WHERE campaign_id=${id} AND state IN ('SUCCEEDED','FAILED')`) === 4 ||
    queueDepth(), 'forwarded requests issued from MySQL', 60000)
  await waitFor(async () => (await preflight(id, 'rebuild')).allowed || failing(await preflight(id, 'rebuild')), 'rebuild preflight', 30000)
  const rebuilt = await admin(PORTS.a, `/campaigns/${id}/rebuild`, { method: 'POST', body: { reason: '验收：积压消化后重建' } })
  assert.equal(rebuilt.status, 200, JSON.stringify(rebuilt.body))
  assert.equal((await admin(PORTS.a, `/campaigns/${id}/resume`, { method: 'POST', body: { reason: '验收：恢复' } })).status, 200)
  const tokens = await pool([100211, 100212, 100213, 100214], 4, (u) => testUser(u))
  for (let i = 0; i < 4; i++) {
    const r = await call(G, '/api/v1/marketing/claims/' + requests[i], { token: tokens[i] })
    assert.equal(r.data.state, 'SUCCEEDED', 'forwarded request kept its voucher')
    const again = await claim(G, id, tokens[i], 'dup-' + uuid())
    assert.equal(again.data.reason, 'ALREADY_CLAIMED', 'holders rebuilt from MySQL')
  }
  const l = ledger(id)
  assert.equal(l.vouchers, 4)
  assert.equal(l.redisStock, l.remaining)
  assert.equal(l.duplicateHolders, 0)
  assert.ok((await reconcile(PORTS.a, id)).ok)
  ok('after the queue drained: 4 vouchers issued from MySQL, rebuild + resume, holders kept, no duplicates')
}

// ---------------------------------------------------------------------------------------------------------
// QA additions (independent acceptance, 2026-12-13)
// ---------------------------------------------------------------------------------------------------------
const pause = (base, id, reason) => admin(base, `/campaigns/${id}/pause`, { method: 'POST', body: { reason } })

/** Stream pending before a rebuild: run while the halted relay instance still owns unacknowledged entries. */
async function pendingCheck() {
  const name = arg('name')
  const { id } = loadState()[name]
  const base = PORTS.b
  const pending = Number(redis('XPENDING', `starhub:mkt:{${id}}:stream`, 'relay').split(/\r?\n/)[0] || 0)
  assert.ok(pending > 0, 'stream entries still pending after the relay halted: ' + pending)
  assert.equal((await pause(base, id, '验收：Stream pending 时尝试重建')).status, 200)
  const p = (await admin(base, `/campaigns/${id}/preflight?op=rebuild`)).data
  assert.equal(p.allowed, false)
  assert.ok(failing(p).includes('STREAM_DRAINED'), JSON.stringify(failing(p)))
  const refused = await admin(base, `/campaigns/${id}/rebuild`, { method: 'POST', body: { reason: '验收：pending 未清时重建' } })
  assert.equal(refused.status, 409, JSON.stringify(refused.body))
  assert.equal(num(`SELECT epoch FROM campaign WHERE id=${id}`), 1)
  remember(name + '-paused', true)
  ok(`${pending} Stream entries pending: rebuild preflight blocked on ${failing(p).join(', ')}; rebuild 409, epoch unchanged`)
}

/** After convergence: the paused campaign passes the resume checks and is resumed with a reason. */
async function resumeAfter() {
  const name = arg('name')
  const { id } = loadState()[name]
  const base = await alive()
  await waitFor(async () => (await admin(base, `/campaigns/${id}/preflight?op=resume`)).data.allowed ||
    failing((await admin(base, `/campaigns/${id}/preflight?op=resume`)).data), 'resume preflight', 30000)
  const r = await admin(base, `/campaigns/${id}/resume`, { method: 'POST', body: { reason: '验收：pending 清空后恢复' } })
  assert.equal(r.status, 200, JSON.stringify(r.body))
  ok(`${name}: resume checks pass after the pending entries were taken over`)
}

/** RabbitMQ ready=0 but unacked>0 (worker holds the only message): rebuild must be refused. */
async function unackedStart() {
  const c = await campaign(PORTS.a, { total: 10, title: 'unacked 阻断重建' })
  await warm(PORTS.a, c.id)
  const { tokens, results } = await claimMany(PORTS.a, c.id, 1, 100231)
  assert.equal(results[0].status, 202, JSON.stringify(results[0].body))
  await waitFor(() => { const q = queueDepth(); return (q.ready === 0 && q.unacked >= 1) || q }, 'ready=0 and unacked>0', 20000)
  const q = queueDepth()
  assert.equal((await pause(PORTS.b, c.id, '验收：unacked 时尝试重建')).status, 200)
  const p = (await admin(PORTS.b, `/campaigns/${c.id}/preflight?op=rebuild`)).data
  const fails = failing(p)
  assert.equal(p.allowed, false)
  assert.ok(!fails.includes('QUEUE_READY_ZERO'), 'ready really is 0: ' + JSON.stringify(fails))
  assert.ok(fails.includes('QUEUE_UNACKED_ZERO') || fails.includes('WORKERS_IDLE'), JSON.stringify(fails))
  const refused = await admin(PORTS.b, `/campaigns/${c.id}/rebuild`, { method: 'POST', body: { reason: '验收：unacked 时重建' } })
  assert.equal(refused.status, 409, JSON.stringify(refused.body))
  assert.equal(num(`SELECT epoch FROM campaign WHERE id=${c.id}`), 1)
  remember('unacked', { id: c.id, requestId: results[0].data.requestId, user: 100231 })
  ok(`queue ready=${q.ready} unacked=${q.unacked}: preflight blocked on ${fails.join(', ')}; rebuild 409, epoch unchanged`)
}

async function unackedFinish() {
  const { id, requestId, user } = loadState().unacked
  await converge(id, 1, 90000)
  await waitFor(async () => (await preflight(id, 'rebuild')).allowed || failing(await preflight(id, 'rebuild')), 'rebuild allowed once acked', 30000)
  const rebuilt = await admin(PORTS.a, `/campaigns/${id}/rebuild`, { method: 'POST', body: { reason: '验收：unacked 处理完后重建' } })
  assert.equal(rebuilt.status, 200, JSON.stringify(rebuilt.body))
  assert.equal((await admin(PORTS.a, `/campaigns/${id}/resume`, { method: 'POST', body: { reason: '验收：恢复' } })).status, 200)
  const token = await testUser(user)
  assert.equal((await call(G, '/api/v1/marketing/claims/' + requestId, { token })).data.state, 'SUCCEEDED')
  assert.equal((await claim(G, id, token, 'again-' + uuid())).data.reason, 'ALREADY_CLAIMED', 'holder kept by the rebuild')
  const l = ledger(id)
  assert.equal(l.vouchers, 1)
  assert.equal(l.redisStock, l.remaining)
  assert.ok((await reconcile(PORTS.a, id)).ok)
  ok('after the held message was committed and acked: rebuild + resume allowed, holder kept, Redis = MySQL')
}

/** Concurrent administrators: rebuild and resume submitted 6 times at once on both instances. */
async function concurrentRecoveryStart() {
  const c = await campaign(PORTS.a, { total: 10, title: '并发恢复请求' })
  await warm(PORTS.a, c.id)
  const { results } = await claimMany(G, c.id, 3, 100241)
  assert.ok(results.every((r) => r.status === 202))
  await converge(c.id, 3, 60000)
  const removed = loseRedis(c.id)
  await brokenAndPaused(c.id, await testUser(100297))
  remember('concurrent', { id: c.id })
  ok(`3 vouchers issued, Redis lost (${removed} keys), campaign paused`)
}

async function concurrentRecoveryFinish() {
  const { id } = loadState().concurrent
  await waitFor(async () => (await preflight(id, 'rebuild')).allowed || failing(await preflight(id, 'rebuild')), 'rebuild preflight', 30000)
  const rebuilds = await Promise.all(Array.from({ length: 6 }, (_, i) =>
    admin(i % 2 ? PORTS.a : PORTS.b, `/campaigns/${id}/rebuild`, { method: 'POST', body: { reason: '验收：并发重建 ' + i } })))
  const statuses = rebuilds.map((r) => r.status)
  assert.ok(statuses.every((s) => s === 200 || s === 409), 'rebuild answers ' + JSON.stringify(statuses))
  const okRebuilds = statuses.filter((s) => s === 200).length
  assert.ok(okRebuilds >= 1)
  assert.equal(num(`SELECT epoch FROM campaign WHERE id=${id}`), 1 + okRebuilds, 'one epoch step per successful rebuild')
  assert.equal(Number(redis('GET', `starhub:mkt:{${id}}:stock`)), 7, 'stock rebuilt from MySQL, never back to the full 10')
  const resumes = await Promise.all(Array.from({ length: 6 }, (_, i) =>
    admin(i % 2 ? PORTS.a : PORTS.b, `/campaigns/${id}/resume`, { method: 'POST', body: { reason: '验收：并发恢复 ' + i } })))
  const rs = resumes.map((r) => r.status)
  assert.ok(rs.every((s) => s === 200 || s === 409), 'resume answers ' + JSON.stringify(rs))
  assert.ok(rs.includes(200))
  const ops = (await admin(PORTS.a, `/ops?campaignId=${id}&limit=100`)).data
  assert.equal(ops.filter((o) => o.action === 'REBUILD').length, okRebuilds, 'one REBUILD log per success')
  assert.equal(ops.filter((o) => o.action === 'RESUME').length, rs.filter((s) => s === 200).length, 'one RESUME log per success')
  // Business after the concurrent recovery: 3 holders kept, 7 places left, no oversell.
  const tokens = await pool([100241, 100242, 100243], 3, (u) => testUser(u))
  for (const t of tokens) assert.equal((await claim(G, id, t, 'dup-' + uuid())).data.reason, 'ALREADY_CLAIMED')
  const fresh = await claimMany(G, id, 9, 100261)
  assert.equal(fresh.results.filter((r) => r.status === 202).length, 7)
  assert.equal(fresh.results.filter((r) => r.data?.reason === 'SOLD_OUT').length, 2)
  await converge(id, 10, 60000)
  const l = ledger(id)
  assert.equal(l.vouchers, 10); assert.equal(l.remaining, 0); assert.equal(l.redisStock, 0); assert.equal(l.oversold, 0)
  assert.equal(l.duplicateHolders, 0)
  assert.ok((await reconcile(PORTS.a, id)).ok)
  remember('concurrentResult', { rebuild: statuses, resume: rs })
  ok(`6 concurrent rebuilds → ${JSON.stringify(statuses)}, epoch 1→${1 + okRebuilds}, stock 7 (not 10); 6 resumes → ${JSON.stringify(rs)}; then sold out at exactly 10`)
}

/** Compensation: the database refuses accepted requests (campus changed under them); places return exactly once. */
async function compensationStart() {
  const c = await campaign(PORTS.a, { total: 10, title: '补偿退回' })
  await warm(PORTS.a, c.id)
  const { results } = await claimMany(G, c.id, 5, 100271)
  assert.ok(results.every((r) => r.status === 202))
  await waitFor(() => queueDepth().ready >= 5 || queueDepth(), 'messages queued', 20000)
  assert.equal(Number(redis('GET', `starhub:mkt:{${c.id}}:stock`)), 5)
  // Fault injection on the isolated test schema: the campaign's campus changes after admission.
  sql(`UPDATE campaign SET campus_id=2, updated_at=UTC_TIMESTAMP(3) WHERE id=${c.id}`)
  remember('compensation', { id: c.id, requests: results.map((r) => r.data.requestId) })
  ok('5 accepted (Redis stock 5), then the campaign campus changed in MySQL before the workers ran')
}

async function compensationFinish() {
  const { id, requests } = loadState().compensation
  // Instance a consumes (its scheduled compensator runs only at start-up), instance b has no worker.
  await waitFor(() => num(`SELECT COUNT(*) FROM claim_compensation WHERE campaign_id=${id}`) === 5 ||
    sql(`SELECT state, IFNULL(reason,'') FROM claim_request WHERE campaign_id=${id}`), 'five refused requests', 60000)
  const pendingRows = sql(`SELECT request_id FROM claim_compensation WHERE campaign_id=${id} AND state='PENDING'`).split(/\s+/).filter(Boolean)
  // Eight administrators press RETRY on every pending compensation at the same moment, on both instances.
  const clicks = await Promise.all(pendingRows.flatMap((requestId) => Array.from({ length: 8 }, (_, i) =>
    admin(i % 2 ? PORTS.a : PORTS.b, '/anomalies/act', {
      method: 'POST', body: { campaignId: String(id), requestId, action: 'RETRY', reason: '验收：并发补偿重试' + i } }))))
  const statuses = clicks.map((r) => r.status)
  assert.ok(statuses.every((s) => s === 200 || s === 409), 'admin retries ' + JSON.stringify(statuses))
  const done = clicks.filter((r) => r.status === 200 && r.data?.after === 'DONE').length
  assert.equal(done, pendingRows.length, 'exactly one successful return per pending compensation')
  await waitFor(() => num(`SELECT COUNT(*) FROM claim_compensation WHERE campaign_id=${id} AND state='DONE'`) === 5 ||
    sql(`SELECT state FROM claim_compensation WHERE campaign_id=${id}`), 'five compensations done', 60000)
  sql(`UPDATE campaign SET campus_id=1, updated_at=UTC_TIMESTAMP(3) WHERE id=${id}`)
  assert.equal(num(`SELECT COUNT(*) FROM claim_request WHERE campaign_id=${id} AND state='FAILED' AND reason='CAMPUS_MISMATCH'`), 5)
  assert.equal(num(`SELECT COUNT(*) FROM voucher WHERE campaign_id=${id}`), 0)
  assert.equal(Number(redis('GET', `starhub:mkt:{${id}}:stock`)), 10, 'each place returned exactly once')
  assert.equal(num(`SELECT remaining FROM campaign WHERE id=${id}`), 10)
  assert.equal(Number(redis('HLEN', `starhub:mkt:{${id}}:returned`) || 0), 5, 'returned set holds each request once')
  // Students see a final failure and can claim again with new keys; nothing is issued twice.
  const tokens = await pool([100271, 100272, 100273, 100274, 100275], 5, (u) => testUser(u))
  for (let i = 0; i < 5; i++) {
    const r = await call(G, '/api/v1/marketing/claims/' + requests[i], { token: tokens[i] })
    assert.equal(r.data.state, 'FAILED', JSON.stringify(r.body))
  }
  const again = await Promise.all(tokens.map((t) => claim(G, id, t, 'again-' + uuid())))
  assert.ok(again.every((r) => r.status === 202), JSON.stringify(again.map((r) => r.body)))
  await converge(id, 10, 60000)
  const l = ledger(id)
  assert.equal(l.vouchers, 5); assert.equal(l.remaining, 5); assert.equal(l.redisStock, 5); assert.equal(l.duplicateHolders, 0)
  assert.equal(l.openCompensations, 0)
  assert.ok((await reconcile(PORTS.a, id)).ok)
  remember('compensationResult', { pendingAtClick: pendingRows.length, clicks: statuses.length, ok: done,
    conflicts: statuses.filter((s) => s === 409).length })
  ok(`5 refused by MySQL (CAMPUS_MISMATCH) → ${clicks.length} concurrent admin RETRY on ${pendingRows.length} pending rows: ` +
    `${done} returned, ${statuses.filter((s) => s === 409).length} refused 409; 5 DONE, Redis back to 10 once; re-claimed → 5 vouchers, Redis = MySQL = 5`)
}
/** A message admitted under epoch 1 arrives after an administrator rebuilt the campaign (epoch 2). */
function mq(op, file) {
  const out = execFileSync('java', ['-cp', env.V08_AMQP_CP, 'tests/v08/MqTool.java', op, SCHEMA_NAME, file], { encoding: 'utf8' })
  return out.trim()
}
const SCHEMA_NAME = env.DB_USER
async function lateStart() {
  const c = await campaign(PORTS.a, { total: 10, title: '迟到消息' })
  await warm(PORTS.a, c.id)
  const { results } = await claimMany(G, c.id, 3, 100281)
  assert.ok(results.every((r) => r.status === 202))
  await waitFor(() => queueDepth().ready >= 3 || queueDepth(), 'messages queued', 20000)
  const file = `.local/${SCHEMA_NAME}-late.txt`
  const taken = mq('take', file)
  assert.equal(taken, 'taken 3', taken)
  assert.equal(queueDepth().ready, 0)
  remember('late', { id: c.id, file, requests: results.map((r) => r.data.requestId) })
  ok('3 accepted and forwarded, then held outside RabbitMQ (simulated delayed delivery)')
}

async function lateFinish() {
  const { id, file, requests } = loadState().late
  assert.equal((await pause(PORTS.a, id, '验收：迟到消息')).status, 200)
  await waitFor(async () => (await preflight(id, 'rebuild')).allowed || failing(await preflight(id, 'rebuild')), 'rebuild preflight', 30000)
  const rebuilt = await admin(PORTS.a, `/campaigns/${id}/rebuild`, { method: 'POST', body: { reason: '验收：消息未到时重建' } })
  assert.equal(rebuilt.status, 200, JSON.stringify(rebuilt.body))
  assert.equal(num(`SELECT epoch FROM campaign WHERE id=${id}`), 2)
  assert.equal(Number(redis('GET', `starhub:mkt:{${id}}:stock`)), 10, 'nothing persisted yet: MySQL says 10')
  assert.equal(mq('put', file), 'published 3')
  await waitFor(() => num(`SELECT COUNT(*) FROM claim_request WHERE campaign_id=${id} AND state='RECONCILING' AND reason='STALE_EPOCH'`) === 3 ||
    sql(`SELECT state, IFNULL(reason,'') FROM claim_request WHERE campaign_id=${id}`), 'late messages parked', 30000)
  await waitFor(() => queueDepth().ready === 0 && queueDepth().unacked === 0, 'late messages acked', 20000)
  assert.equal(num(`SELECT COUNT(*) FROM voucher WHERE campaign_id=${id}`), 0, 'late messages never issue')
  assert.equal(num(`SELECT remaining FROM campaign WHERE id=${id}`), 10, 'late messages never take stock')
  assert.equal(Number(redis('GET', `starhub:mkt:{${id}}:stock`)), 10)
  const anomalies = (await admin(PORTS.a, `/campaigns/${id}/anomalies`)).data
  const stale = anomalies.filter((a) => a.category === 'STALE_EPOCH')
  assert.equal(stale.length, 3, JSON.stringify(anomalies.map((a) => a.category)))
  const blocked = await preflight(id, 'resume')
  for (const requestId of requests) {
    const r = await admin(PORTS.b, '/anomalies/act', { method: 'POST', body: { campaignId: String(id), requestId, action: 'CLOSE', reason: '验收：迟到旧纪元消息人工关闭' } })
    assert.equal(r.status, 200, JSON.stringify(r.body))
  }
  assert.equal(Number(redis('GET', `starhub:mkt:{${id}}:stock`)), 10, 'closing returns nothing')
  await waitFor(async () => (await preflight(id, 'resume')).allowed || failing(await preflight(id, 'resume')), 'resume preflight', 30000)
  assert.equal((await admin(PORTS.a, `/campaigns/${id}/resume`, { method: 'POST', body: { reason: '验收：关闭迟到消息后恢复' } })).status, 200)
  const tokens = await pool([100281, 100282, 100283], 3, (u) => testUser(u))
  for (const t of tokens) {
    const r = await claim(G, id, t, 'retry-' + uuid())
    assert.equal(r.status, 202, JSON.stringify(r.body))
    assert.equal((await settle(G, t, r.data.requestId)).state, 'SUCCEEDED')
  }
  const l = ledger(id)
  assert.equal(l.vouchers, 3); assert.equal(l.remaining, 7); assert.equal(l.redisStock, 7); assert.equal(l.duplicateHolders, 0)
  assert.ok((await reconcile(PORTS.a, id)).ok)
  ok(`rebuild to epoch 2, then 3 epoch-1 messages arrive: parked STALE_EPOCH (no voucher, no stock), resume preflight before CLOSE allowed=${blocked.allowed}; CLOSE ×3 (no return), re-claimed → 3 vouchers, Redis = MySQL = 7`)
}

/** Independent ledger audit of every campaign in the test schema (SQL + Redis, not the service's reconciler). */
async function audit() {
  const rows = sql(`SELECT c.id, c.total, c.remaining, c.epoch,
      (SELECT COUNT(*) FROM voucher v WHERE v.campaign_id=c.id),
      (SELECT COUNT(DISTINCT v.user_id) FROM voucher v WHERE v.campaign_id=c.id),
      (SELECT COUNT(*) FROM voucher v WHERE v.campaign_id=c.id AND v.state='REDEEMED'),
      (SELECT COUNT(*) FROM voucher_redemption r JOIN voucher v ON v.id=r.voucher_id WHERE v.campaign_id=c.id),
      (SELECT COUNT(*) FROM voucher v LEFT JOIN voucher_redemption r ON r.voucher_id=v.id WHERE v.campaign_id=c.id AND v.state='REDEEMED' AND r.id IS NULL),
      (SELECT COUNT(*) FROM voucher_redemption r JOIN voucher v ON v.id=r.voucher_id WHERE v.campaign_id=c.id AND v.state<>'REDEEMED'),
      (SELECT COUNT(*) FROM voucher v WHERE v.campaign_id=c.id AND v.state='ISSUED' AND v.expires_at<UTC_TIMESTAMP(3)),
      (SELECT COUNT(*) FROM claim_request q WHERE q.campaign_id=c.id AND q.state='PROCESSING'),
      (SELECT COUNT(*) FROM claim_request q WHERE q.campaign_id=c.id AND q.state='RECONCILING'),
      (SELECT COUNT(*) FROM claim_compensation k WHERE k.campaign_id=c.id AND k.state IN ('PENDING','VERIFY','HELD')),
      (SELECT COUNT(*) FROM claim_compensation k WHERE k.campaign_id=c.id AND k.state='DONE'),
      (SELECT COUNT(*) FROM campaign_event e WHERE e.campaign_id=c.id AND e.type='CLAIM_SUCCEEDED'),
      IFNULL(c.paused_reason,'')
    FROM campaign c WHERE c.warmed_at IS NOT NULL ORDER BY c.id`).split(/\r?\n/).filter(Boolean)
  const report = []
  const bad = []
  for (const line of rows) {
    const f = line.split('\t')
    const [id, total, remaining, epoch, vouchers, holders, redeemed, records, redeemedNoRecord, recordNotRedeemed, expiredIssued,
      processing, reconciling, openComp, doneComp, successEvents] = f.slice(0, 16).map(Number)
    const redisStockRaw = redis('GET', `starhub:mkt:{${id}}:stock`)
    const redisStock = redisStockRaw === '' ? null : Number(redisStockRaw)
    const returned = Number(redis('HLEN', `starhub:mkt:{${id}}:returned`) || 0)
    const released = Number(redis('GET', `starhub:mkt:{${id}}:released`) || 0)
    const r = { id, released, total, remaining, epoch, vouchers, holders, redeemed, records, expiredIssued, processing, reconciling, openComp,
      doneComp, returned, successEvents, redisStock, paused: f[16] !== '' }
    const problems = []
    if (remaining + vouchers !== total) problems.push('total != remaining + vouchers')
    if (remaining < 0 || vouchers > total) problems.push('oversold')
    if (holders !== vouchers) problems.push('duplicate holder')
    if (redeemed !== records || redeemedNoRecord || recordNotRedeemed) problems.push('redemption records do not match')
    if (successEvents !== vouchers) problems.push('success events != vouchers')
    if (processing) problems.push('PROCESSING left')
    if (reconciling) problems.push('RECONCILING left')
    if (openComp) problems.push('open compensations')
    // Redis = MySQL remaining - places an administrator closed without returning (Lua: stock + holders + released = total).
    if (redisStock !== null && redisStock !== remaining - released) problems.push(`Redis ${redisStock} != MySQL ${remaining} - released ${released}`)
    if (returned > doneComp + released) problems.push(`Redis returned ${returned} > DONE ${doneComp} + released ${released}`)
    r.problems = problems
    if (problems.length) bad.push(r)
    report.push(r)
  }
  const totals = report.reduce((a, r) => ({ campaigns: a.campaigns + 1, total: a.total + r.total, remaining: a.remaining + r.remaining,
    vouchers: a.vouchers + r.vouchers, redeemed: a.redeemed + r.redeemed, records: a.records + r.records,
    expiredIssued: a.expiredIssued + r.expiredIssued, compensationsDone: a.compensationsDone + r.doneComp,
    returned: a.returned + r.returned }), { campaigns: 0, total: 0, remaining: 0, vouchers: 0, redeemed: 0, records: 0, expiredIssued: 0,
    compensationsDone: 0, returned: 0 })
  const dupRedeem = num('SELECT COUNT(*) - COUNT(DISTINCT voucher_id) FROM voucher_redemption')
  const dupCodes = num('SELECT COUNT(*) - COUNT(DISTINCT code) FROM voucher')
  writeFileSync('.local/v08-audit.json', JSON.stringify({ totals, dupRedeem, dupCodes, bad, campaigns: report }, null, 2))
  assert.equal(dupRedeem, 0, 'duplicate redemption rows')
  assert.equal(dupCodes, 0, 'duplicate codes')
  assert.deepEqual(bad.map((b) => ({ id: b.id, problems: b.problems })), [], 'audit problems')
  ok(`independent audit of ${totals.campaigns} campaigns: total ${totals.total} = remaining ${totals.remaining} + vouchers ${totals.vouchers}; ` +
    `redeemed ${totals.redeemed} = records ${totals.records}; expired unredeemed ${totals.expiredIssued} kept their places; ` +
    `compensations DONE ${totals.compensationsDone}, Redis returned ${totals.returned}; no PROCESSING/RECONCILING/open compensation`)
}

async function reconcileAll() {
  const ids = sql("SELECT id FROM campaign WHERE warmed_at IS NOT NULL").split(/\s+/).filter(Boolean)
  const bad = []
  for (const id of ids) {
    const r = await reconcile(PORTS.b, id)
    const serious = r.problems.filter((p) => p.severity === 'BLOCKING' || p.severity === 'ERROR')
    if (serious.length) bad.push({ id, problems: serious.map((p) => p.code) })
    const anomalies = (await admin(PORTS.b, `/campaigns/${id}/anomalies`)).data
    if (anomalies.length) bad.push({ id, anomalies: anomalies.map((a) => a.category) })
  }
  assert.deepEqual(bad, [], 'campaigns with problems')
  const runs = num('SELECT COUNT(*) FROM reconcile_run')
  ok(`${ids.length} campaigns reconciled on instance b without BLOCKING/ERROR problems or open anomalies (${runs} stored runs)`)
}

try {
  if (phase === 'fault-start') await faultStart()
  else if (phase === 'fault-converge') await faultConverge()
  else if (phase === 'lost-start') await lostStart()
  else if (phase === 'lost-finish') await lostFinish()
  else if (phase === 'queued-start') await queuedStart()
  else if (phase === 'queued-finish') await queuedFinish()
  else if (phase === 'reconcile-all') await reconcileAll()
  else if (phase === 'pending-check') await pendingCheck()
  else if (phase === 'resume') await resumeAfter()
  else if (phase === 'unacked-start') await unackedStart()
  else if (phase === 'unacked-finish') await unackedFinish()
  else if (phase === 'concurrent-start') await concurrentRecoveryStart()
  else if (phase === 'concurrent-finish') await concurrentRecoveryFinish()
  else if (phase === 'compensation-start') await compensationStart()
  else if (phase === 'compensation-finish') await compensationFinish()
  else if (phase === 'late-start') await lateStart()
  else if (phase === 'late-finish') await lateFinish()
  else if (phase === 'audit') await audit()
  else throw Error('Unknown phase ' + phase)
} catch (error) {
  console.error(error)
  process.exit(1)
}
