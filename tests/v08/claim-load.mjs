// V0.8 contention test, run once with the gateway limiter on and once with it off:
//   node tests/v08/claim-load.mjs --mode limited   --users 1000 --stock 100 --concurrency 200
//   node tests/v08/claim-load.mjs --mode unlimited --users 1000 --stock 100 --concurrency 200
// N distinct real students (normal login) compete for S vouchers through the gateway. Every student
// sends a first request and three retries: retry 1 reuses the first Idempotency-Key, retries 2 and 3
// use new keys. Each student has its own client address (X-Forwarded-For from the trusted loopback
// proxy). A 429 is handled like the web client does: wait Retry-After + jitter, resend with the same
// key. Business refusals, rate limits and system errors are counted separately; HTTP acceptance time
// (202 latency) is reported apart from the issue time (MySQL voucher.created_at − accepted_at).
// Writes .local/v08-claim-load-<mode>.json; exits non-zero on any failed assertion.
import { writeFileSync } from 'node:fs'
import {
  PORTS, call, campaign, claim, converge, latency, ledger, pool, reconcile, sql, testUser, warm, withBackoff, xff,
} from './lib.mjs'

const arg = (name, fallback) => {
  const i = process.argv.indexOf('--' + name)
  return i > 0 ? process.argv[i + 1] : fallback
}
const MODE = arg('mode', 'limited')
const USERS = Number(arg('users', 1000)), STOCK = Number(arg('stock', 100)), CONCURRENCY = Number(arg('concurrency', 200))
const LOGIN_CONCURRENCY = Number(arg('login-concurrency', 32))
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
  if (r.status === 429) return 'RATE_LIMITED_FINAL'
  return 'HTTP_' + r.status
}
const BUSINESS = /^(ACCEPTED_202|SAME_KEY_(PROCESSING|SUCCEEDED|FAILED)|REFUSED_(SOLD_OUT|ALREADY_CLAIMED))$/

const report = { mode: MODE, users: USERS, stock: STOCK, concurrency: CONCURRENCY, startedAt: new Date().toISOString() }
const failures = []
const check = (condition, message) => { if (!condition) failures.push(message) }

try {
  const c = await campaign(PORTS.a, { total: STOCK, title: '并发验收券 ' + MODE })
  await warm(PORTS.a, c.id)
  report.campaignId = String(c.id)

  const loginStarted = performance.now()
  const ids = Array.from({ length: USERS }, (_, i) => 100001 + i)
  const tokens = await pool(ids, LOGIN_CONCURRENCY, (id) => testUser(id))
  report.loginMs = Math.round(performance.now() - loginStarted)
  check(new Set(tokens).size === USERS, 'every student has an own session')

  const plan = []
  tokens.forEach((token, user) => {
    const first = 'load-' + crypto.randomUUID()
    const ip = xff(20000 + user)
    plan.push({ user, attempt: 0, token, key: first, ip })
    plan.push({ user, attempt: 1, token, key: first, ip })
    plan.push({ user, attempt: 2, token, key: 'load-' + crypto.randomUUID(), ip })
    plan.push({ user, attempt: 3, token, key: 'load-' + crypto.randomUUID(), ip })
  })
  shuffle(plan)

  const started = performance.now()
  const sends = []
  const results = await pool(plan, CONCURRENCY, async (p) => {
    const r = await withBackoff(async () => {
      const one = await claim(G, c.id, p.token, p.key, p.ip)
      sends.push(one)
      return one
    })
    return { ...p, ...r }
  })
  const elapsed = performance.now() - started

  const classes = {}
  for (const r of results) {
    r.kind = classify(r)
    classes[r.kind] = (classes[r.kind] ?? 0) + 1
  }
  const httpByStatus = {}
  for (const s of sends) httpByStatus[s.status] = (httpByStatus[s.status] ?? 0) + 1
  const systemErrors = results.filter((r) => !BUSINESS.test(r.kind) && r.kind !== 'RATE_LIMITED_FINAL')
  report.logicalRequests = results.length
  report.httpRequests = sends.length
  report.httpByStatus = httpByStatus
  report.outcomes = classes
  report.breakdown = {
    business: results.filter((r) => BUSINESS.test(r.kind)).length,
    businessRefusals: (classes.REFUSED_SOLD_OUT ?? 0) + (classes.REFUSED_ALREADY_CLAIMED ?? 0),
    rateLimitedResponses: sends.filter((s) => s.status === 429).length,
    rateLimitedAfterRetries: classes.RATE_LIMITED_FINAL ?? 0,
    systemErrors: systemErrors.length,
  }
  report.errorRate = systemErrors.length / results.length
  report.rateLimitRate = report.breakdown.rateLimitedResponses / sends.length
  report.durationMs = Math.round(elapsed)
  report.throughputRps = Math.round(sends.length / (elapsed / 1000))
  report.httpLatencyMs = latency(sends.map((s) => s.ms))
  report.acceptLatencyMs = latency(sends.filter((s) => s.status === 202).map((s) => s.ms))
  report.systemErrorSamples = systemErrors.slice(0, 10).map((r) => ({ kind: r.kind, status: r.status, body: r.body, error: r.error }))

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
  report.acceptedUsers = winners.size
  check(systemErrors.length === 0, `${systemErrors.length} system errors`)
  if (MODE === 'unlimited') check(report.breakdown.rateLimitedResponses === 0, 'limiter is off but 429 seen')
  // With the limiter on, a user whose retries were all limited may legitimately never get in.
  check(winners.size <= Math.min(STOCK, USERS), `accepted users ${winners.size}`)
  if ((classes.REFUSED_SOLD_OUT ?? 0) > 0) check(winners.size === Math.min(STOCK, USERS), `sold out with ${winners.size} accepted`)

  report.convergeMs = await converge(c.id, winners.size, Number(arg('converge-timeout', 180000)))
  const l = ledger(c.id)
  report.ledger = l
  check(l.vouchers === winners.size, `vouchers ${l.vouchers} for ${winners.size} accepted`)
  check(l.holders === l.vouchers, `holders ${l.holders}`)
  check(l.balanced, 'remaining + vouchers = total')
  check(l.redisStock === l.remaining, `Redis stock ${l.redisStock} vs MySQL ${l.remaining}`)
  check(l.duplicateHolders === 0 && l.duplicateRequests === 0, 'duplicate vouchers')
  check(l.oversold === 0, 'oversold')
  check(l.unresolved === 0, `unresolved ${l.unresolved}`)
  check(l.failed === 0, `failed requests ${l.failed}`)
  check(l.successEvents === l.vouchers, `success events ${l.successEvents}`)
  check(l.streamPending === 0, `stream pending ${l.streamPending}`)
  check(l.queue.ready === 0 && l.queue.unacked === 0, 'RabbitMQ backlog ' + JSON.stringify(l.queue))

  // Issue time: from acceptance (Redis admission, written by the consumer) to the committed voucher.
  const issue = sql(`SELECT TIMESTAMPDIFF(MICROSECOND, r.accepted_at, v.created_at) DIV 1000 FROM voucher v
      JOIN claim_request r ON r.request_id=v.request_id WHERE v.campaign_id=${c.id}`).split(/\s+/).filter(Boolean).map(Number)
  report.issueLatencyMs = latency(issue)
  const rec = await reconcile(PORTS.a, c.id)
  report.reconcile = { ok: rec.ok, problems: rec.problems.map((p) => p.code) }
  check(rec.ok, 'reconcile after load: ' + JSON.stringify(rec.problems))

  for (const [user, requestId] of [...winners.entries()].slice(0, 20)) {
    const r = await call(G, '/api/v1/marketing/claims/' + requestId, { token: tokens[user], ip: xff(20000 + user) })
    if (r.data?.state !== 'SUCCEEDED' || !r.data.voucher) failures.push(`result of user ${user}: ${JSON.stringify(r.body)}`)
  }
} catch (error) {
  failures.push(String(error?.stack ?? error))
}

report.failures = failures
report.passed = failures.length === 0
report.finishedAt = new Date().toISOString()
writeFileSync(`.local/v08-claim-load-${MODE}.json`, JSON.stringify(report, null, 2))
console.log(JSON.stringify(report, null, 2))
process.exit(report.passed ? 0 : 1)
