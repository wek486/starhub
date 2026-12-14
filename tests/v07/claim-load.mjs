// V0.7 contention test: N distinct real students (normal login through the Gateway) compete for S
// vouchers. Every student sends one first request and three retries: retry 1 reuses the first
// Idempotency-Key, retries 2 and 3 use new keys. All requests are shuffled and sent with a fixed
// concurrency through the Gateway, alternating nothing: the Gateway balances between both
// marketing instances. Writes .local/v07-load.json; exits non-zero on any failed assertion.
//   node tests/v07/claim-load.mjs --users 1000 --stock 100 --concurrency 200
import { writeFileSync } from 'node:fs'
import {
  PORTS, call, campaign, claim, converge, ledger, percentile, pool, testUser, warm,
} from './lib.mjs'

const arg = (name, fallback) => {
  const i = process.argv.indexOf('--' + name)
  return i > 0 ? Number(process.argv[i + 1]) : fallback
}
const USERS = arg('users', 1000), STOCK = arg('stock', 100), CONCURRENCY = arg('concurrency', 200)
const LOGIN_CONCURRENCY = arg('login-concurrency', 32)
const G = PORTS.gateway

function shuffle(items) {
  for (let i = items.length - 1; i > 0; i--) {
    const j = Math.floor(Math.random() * (i + 1));
    [items[i], items[j]] = [items[j], items[i]]
  }
  return items
}

function classify(r) {
  if (r.status === 0) return r.error.includes('TimeoutError') ? 'TIMEOUT' : 'NETWORK_ERROR'
  if (r.status === 202) return 'ACCEPTED_202'
  if (r.status === 200) return 'SAME_KEY_' + (r.data?.state ?? 'UNKNOWN')
  if (r.status === 409) return 'REFUSED_' + (r.data?.reason ?? 'UNKNOWN')
  return 'HTTP_' + r.status
}
// Expected business outcomes. Everything else counts as a system error.
const BUSINESS = /^(ACCEPTED_202|SAME_KEY_(PROCESSING|SUCCEEDED|FAILED)|REFUSED_(SOLD_OUT|ALREADY_CLAIMED))$/

const report = { users: USERS, stock: STOCK, concurrency: CONCURRENCY, startedAt: new Date().toISOString() }
const failures = []
const check = (condition, message) => { if (!condition) failures.push(message) }

try {
  const c = await campaign(PORTS.a, { total: STOCK, title: '并发验收券' })
  await warm(PORTS.a, c.id)
  report.campaignId = String(c.id)

  const loginStarted = performance.now()
  const ids = Array.from({ length: USERS }, (_, i) => 100001 + i)
  const tokens = await pool(ids, LOGIN_CONCURRENCY, (id) => testUser(id))
  report.loginMs = Math.round(performance.now() - loginStarted)
  check(new Set(tokens).size === USERS, 'every student has an own session')

  // Attempt 0 and 1 share key K1; attempts 2 and 3 use fresh keys.
  const plan = []
  tokens.forEach((token, user) => {
    const first = 'load-' + crypto.randomUUID()
    plan.push({ user, attempt: 0, token, key: first })
    plan.push({ user, attempt: 1, token, key: first })
    plan.push({ user, attempt: 2, token, key: 'load-' + crypto.randomUUID() })
    plan.push({ user, attempt: 3, token, key: 'load-' + crypto.randomUUID() })
  })
  shuffle(plan)

  const started = performance.now()
  const results = await pool(plan, CONCURRENCY, async (p) => ({ ...p, ...(await claim(G, c.id, p.token, p.key)) }))
  const elapsed = performance.now() - started

  const classes = {}
  for (const r of results) {
    r.kind = classify(r)
    classes[r.kind] = (classes[r.kind] ?? 0) + 1
  }
  const latencies = results.map((r) => r.ms).sort((a, b) => a - b)
  const systemErrors = results.filter((r) => !BUSINESS.test(r.kind))
  const soldOut = classes.REFUSED_SOLD_OUT ?? 0
  report.requests = results.length
  report.classes = classes
  report.soldOut = soldOut
  report.systemErrors = systemErrors.length
  report.errorRate = systemErrors.length / results.length
  report.durationMs = Math.round(elapsed)
  report.throughputRps = Math.round(results.length / (elapsed / 1000))
  report.latencyMs = {
    p50: Math.round(percentile(latencies, 50)), p95: Math.round(percentile(latencies, 95)),
    p99: Math.round(percentile(latencies, 99)), max: Math.round(latencies.at(-1)),
  }
  report.systemErrorSamples = systemErrors.slice(0, 10).map((r) => ({ kind: r.kind, status: r.status, body: r.body, error: r.error }))

  // Per-user consistency: one request id per user, never two places.
  const winners = new Map()
  for (const r of results) {
    const id = r.data?.requestId ?? r.data?.claim?.requestId
    if (r.status === 202 || r.status === 200 || r.data?.reason === 'ALREADY_CLAIMED') {
      if (!id) { failures.push('response without request id ' + JSON.stringify(r.body)); continue }
      const known = winners.get(r.user)
      if (known && known !== id) failures.push(`user ${r.user} has two request ids`)
      winners.set(r.user, id)
    }
  }
  const accepted = winners.size
  report.acceptedUsers = accepted
  check(accepted === Math.min(STOCK, USERS), `accepted users ${accepted}, expected ${Math.min(STOCK, USERS)}`)
  check(systemErrors.length === 0, `${systemErrors.length} system errors`)
  // A same-key retry must answer with the first attempt's result, not a new reservation or a refusal.
  // The shuffle may send either of the two same-key requests first, so compare both ways.
  const byUser = new Map()
  for (const r of results) if (r.attempt < 2) byUser.set(r.user, [...(byUser.get(r.user) ?? []), r])
  let sameKeyPairs = 0
  for (const [user, pair] of byUser) {
    const [x, y] = pair.map((r) => r.data?.requestId ?? r.data?.claim?.requestId ?? null)
    if (x || y) {
      sameKeyPairs++
      if (x !== y) failures.push(`same-key requests of user ${user}: ${pair.map((r) => r.kind).join(' / ')}`)
    }
  }
  report.sameKeyPairsWithReservation = sameKeyPairs

  report.convergeMs = await converge(c.id, accepted, arg('converge-timeout', 180000))
  const l = ledger(c.id)
  report.ledger = l
  check(l.vouchers === STOCK, `vouchers ${l.vouchers}`)
  check(l.holders === STOCK, `holders ${l.holders}`)
  check(l.remaining === 0, `MySQL remaining ${l.remaining}`)
  check(l.redisStock === 0, `Redis stock ${l.redisStock}`)
  check(l.duplicateHolders === 0 && l.duplicateRequests === 0, 'duplicate vouchers')
  check(l.oversold === 0, 'oversold')
  check(l.unresolved === 0, `unresolved ${l.unresolved}`)
  check(l.failed === 0, `failed requests ${l.failed}`)
  check(l.successEvents === STOCK, `success events ${l.successEvents}`)
  check(l.streamLength === STOCK, `stream entries ${l.streamLength}`)
  check(l.streamPending === 0, `stream pending ${l.streamPending}`)
  check(l.queue.ready === 0 && l.queue.unacked === 0, 'RabbitMQ backlog ' + JSON.stringify(l.queue))

  // Every winner sees the same voucher through the result endpoint.
  const sample = [...winners.entries()].slice(0, 20)
  for (const [user, requestId] of sample) {
    const r = await call(G, '/api/v1/marketing/claims/' + requestId, { token: tokens[user] })
    if (r.data?.state !== 'SUCCEEDED' || !r.data.voucher) failures.push(`result of user ${user}: ${JSON.stringify(r.body)}`)
  }
} catch (error) {
  failures.push(String(error?.stack ?? error))
}

report.failures = failures
report.passed = failures.length === 0
report.finishedAt = new Date().toISOString()
writeFileSync('.local/v07-load.json', JSON.stringify(report, null, 2))
console.log(JSON.stringify(report, null, 2))
process.exit(report.passed ? 0 : 1)
