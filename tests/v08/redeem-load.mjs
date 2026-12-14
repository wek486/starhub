// V0.8 redemption contention:
//   node tests/v08/redeem-load.mjs --staff 120
// Round 1: N distinct staff members of shop 1 (test accounts v08u100001.., added to shop_member by
//   infra/test-v08.ps1) redeem the same voucher at the same time through the gateway, each from its
//   own client address and with its own Idempotency-Key. 429s are retried with the same key.
//   Expected: exactly one redemption, everyone else ALREADY_REDEEMED, one row in voucher_redemption.
// Round 2: one staff member sends 60 requests with ONE key and 60 with fresh keys at the same time,
//   directly to both marketing instances. Expected: one state change; every response for the shared
//   key is identical (one redemptionId, or the same stored refusal).
// Writes .local/v08-redeem-load.json.
import { writeFileSync } from 'node:fs'
import {
  PORTS, campaign, latency, num, pool, redeem, remember, loadState, sql, student, testUser, voucherFor, warm,
  withBackoff, xff,
} from './lib.mjs'

const arg = (name, fallback) => {
  const i = process.argv.indexOf('--' + name)
  return i > 0 ? Number(process.argv[i + 1]) : fallback
}
const STAFF = arg('staff', 120)
const G = PORTS.gateway
const report = { staff: STAFF, startedAt: new Date().toISOString() }
const failures = []
const check = (condition, message) => { if (!condition) failures.push(message) }

function summarize(label, results, sends, elapsed) {
  const outcomes = {}
  for (const r of results) {
    const kind = r.status === 200 ? (r.data?.replayed ? 'OK_REPLAYED' : 'OK') : r.status === 0 ? 'NETWORK' :
      r.data?.reason ? `${r.status}_${r.data.reason}` : 'HTTP_' + r.status
    outcomes[kind] = (outcomes[kind] ?? 0) + 1
  }
  const system = results.filter((r) => r.status === 0 || r.status >= 500).length
  return {
    label, logicalRequests: results.length, httpRequests: sends.length, outcomes,
    rateLimitedResponses: sends.filter((s) => s.status === 429).length,
    systemErrors: system, errorRate: system / results.length,
    durationMs: Math.round(elapsed), throughputRps: Math.round(sends.length / (elapsed / 1000)),
    latencyMs: latency(sends.map((s) => s.ms)),
  }
}

try {
  const owner = await student(1)
  const c = await campaign(PORTS.a, { total: 5, title: 'V0.8 核销并发' })
  await warm(PORTS.a, c.id)

  // Round 1: N staff, one voucher, through the gateway.
  const v = await voucherFor(G, c.id, owner)
  const ids = Array.from({ length: STAFF }, (_, i) => 100001 + i)
  const tokens = await pool(ids, 24, (id) => testUser(id))
  const sends = []
  let started = performance.now()
  const results = await pool(tokens, STAFF, async (token, i) => {
    const key = 'race-' + i + '-' + crypto.randomUUID().slice(0, 8)
    const r = await withBackoff(async () => {
      const one = await redeem(G, token, 1, v.code, key, xff(40000 + i))
      sends.push(one)
      return one
    })
    return { ...r, key }
  })
  report.race = summarize('distinct staff, one voucher, gateway', results, sends, performance.now() - started)
  const oks = results.filter((r) => r.status === 200)
  check(oks.length === 1, `round 1: ${oks.length} successful redemptions`)
  check(results.filter((r) => r.status === 409 && r.data?.reason === 'ALREADY_REDEEMED').length === STAFF - 1,
    'round 1: everyone else ALREADY_REDEEMED ' + JSON.stringify(report.race.outcomes))
  check(num(`SELECT COUNT(*) FROM voucher_redemption WHERE voucher_id=${v.voucherId}`) === 1, 'round 1: one record')
  check(sql(`SELECT state FROM voucher WHERE id=${v.voucherId}`) === 'REDEEMED', 'round 1: voucher REDEEMED')
  check(report.race.systemErrors === 0, 'round 1 system errors')

  // Round 2: same staff member, shared key vs fresh keys, both instances, no gateway.
  const w = await voucherFor(G, c.id, await student(3))
  const staff = tokens[0]
  const shared = 'shared-' + crypto.randomUUID()
  const plan = Array.from({ length: 120 }, (_, i) => ({ i, key: i % 2 ? shared : 'fresh-' + crypto.randomUUID() }))
  const sends2 = []
  started = performance.now()
  const results2 = await pool(plan, 120, (p) => withBackoff(async () => {
    const r = await redeem(p.i % 4 < 2 ? PORTS.a : PORTS.b, staff, 1, w.code, p.key)
    sends2.push(r)
    return { ...r, key: p.key }
  }))
  report.keys = summarize('one staff, shared vs fresh keys, both instances', results2, sends2, performance.now() - started)
  const changes = results2.filter((r) => r.status === 200 && !r.data.replayed)
  check(changes.length === 1, `round 2: ${changes.length} state changes`)
  const sharedResponses = results2.filter((r) => r.key === shared)
  const fingerprints = new Set(sharedResponses.map((r) => r.status + ':' + (r.data?.redemptionId ?? r.data?.reason)))
  check(fingerprints.size === 1, 'round 2: shared key answered differently: ' + [...fingerprints].join(', '))
  check(num(`SELECT COUNT(*) FROM voucher_redemption WHERE voucher_id=${w.voucherId}`) === 1, 'round 2: one record')
  check(report.keys.systemErrors === 0, 'round 2 system errors')

  // Round 3 (QA addition): one staff member, ONE key, 120 concurrent requests on both instances for a fresh
  // voucher. Expected: exactly one original redemption, 119 replays of the same redemptionId, one record,
  // the voucher changes state once (redeemed_at never moves afterwards).
  const x = await voucherFor(G, c.id, await testUser(100000 + STAFF + 2))
  const one = 'same-' + crypto.randomUUID()
  const sends3 = []
  started = performance.now()
  const results3 = await pool(Array.from({ length: 120 }, (_, i) => i), 120, (i) => withBackoff(async () => {
    const r = await redeem(i % 2 ? PORTS.a : PORTS.b, tokens[1], 1, x.code, one)
    sends3.push(r)
    return r
  }))
  report.sameKey = summarize('one staff, one key, 120 concurrent, both instances', results3, sends3, performance.now() - started)
  const originals = results3.filter((r) => r.status === 200 && !r.data.replayed)
  check(originals.length === 1, `round 3: ${originals.length} originals`)
  check(results3.every((r) => r.status === 200), 'round 3: every same-key answer is 200 ' + JSON.stringify(report.sameKey.outcomes))
  check(new Set(results3.map((r) => r.data?.redemptionId)).size === 1, 'round 3: one redemptionId')
  check(num(`SELECT COUNT(*) FROM voucher_redemption WHERE voucher_id=${x.voucherId}`) === 1, 'round 3: one record')
  const stamp = sql(`SELECT redeemed_at FROM voucher WHERE id=${x.voucherId}`)
  const replay = await redeem(PORTS.a, tokens[1], 1, x.code, one)
  check(replay.status === 200 && replay.data.replayed === true && replay.data.redemptionId === originals[0]?.data.redemptionId,
    'round 3: later replay returns the same redemption')
  check(sql(`SELECT redeemed_at FROM voucher WHERE id=${x.voucherId}`) === stamp, 'round 3: state changed once (redeemed_at unchanged)')
  check(report.sameKey.systemErrors === 0, 'round 3 system errors')
  // Round 1's winner replays its own key: same redemption, no new row.
  const winnerIndex = results.findIndex((r) => r.status === 200)
  if (winnerIndex >= 0) {
    const again = await redeem(PORTS.b, tokens[winnerIndex], 1, v.code, results[winnerIndex].key)
    check(again.status === 200 && again.data.replayed === true && again.data.redemptionId === results[winnerIndex].data.redemptionId,
      'round 1 winner replay returns the same redemption ' + JSON.stringify(again.body))
    check(num(`SELECT COUNT(*) FROM voucher_redemption WHERE voucher_id=${v.voucherId}`) === 1, 'round 1: still one record')
  }
  report.campaignId = String(c.id)
  remember('codes', [...(loadState().codes ?? []), v.code, w.code, x.code])
} catch (error) {
  failures.push(String(error?.stack ?? error))
}

report.failures = failures
report.passed = failures.length === 0
report.finishedAt = new Date().toISOString()
writeFileSync('.local/v08-redeem-load.json', JSON.stringify(report, null, 2))
console.log(JSON.stringify(report, null, 2))
process.exit(report.passed ? 0 : 1)
