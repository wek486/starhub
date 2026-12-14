// Listing detail load test: same data, same request mix, cache on (Core A 8111) vs off (Core C 8113).
// Measures HTTP latency on the client and SQL statements on the server, split into login,
// campus checks and detail queries. Writes .local/v06-load.json.
//   node tests/v06/load.mjs [--concurrency 32] [--requests 3000] [--warmup 300] [--repeats 3] [--hot 20]
import { writeFileSync } from 'node:fs'
import { PORTS, call, internal, login, sqlIds } from './lib.mjs'

const arg = (name, fallback) => {
  const i = process.argv.indexOf('--' + name)
  return i > 0 ? Number(process.argv[i + 1]) : fallback
}
const concurrency = arg('concurrency', 32)
const requests = arg('requests', 3000)
const warmup = arg('warmup', 300)
const repeats = arg('repeats', 3)
const hotCount = arg('hot', 20)

// Fixed mix: hot campus-1 items, plus 5% requests for a missing id (exercises cached "not found").
const hot = sqlIds(`SELECT id FROM listing WHERE campus_id=1 AND status='ON_SALE' AND id<790000 ORDER BY id LIMIT ${hotCount} OFFSET 100`)
if (hot.length !== hotCount) throw Error('Not enough hot listings')
const target = (n) => (n % 20 === 19 ? '1' : hot[(n - Math.floor(n / 20)) % hot.length])

function percentile(sorted, p) {
  if (!sorted.length) return 0
  return sorted[Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1)]
}

async function run(base, token, total) {
  const latencies = []
  let errors = 0, next = 0
  const started = performance.now()
  await Promise.all(Array.from({ length: concurrency }, async () => {
    while (true) {
      const n = next++
      if (n >= total) return
      const id = target(n)
      try {
        const r = await call(base, '/api/v1/listings/' + id, { token })
        if (r.status !== (id === '1' ? 404 : 200)) errors++
        latencies.push(r.ms)
      } catch {
        errors++
      }
    }
  }))
  const seconds = (performance.now() - started) / 1000
  latencies.sort((a, b) => a - b)
  return {
    requests: total, errors, errorRate: errors / total, seconds: +seconds.toFixed(3),
    throughput: +(total / seconds).toFixed(1),
    p50: +percentile(latencies, 50).toFixed(2), p95: +percentile(latencies, 95).toFixed(2),
    p99: +percentile(latencies, 99).toFixed(2), max: +(latencies.at(-1) ?? 0).toFixed(2),
  }
}

const statements = (m) => ({
  login: m.sql['StudentMapper.find'] ?? 0,
  campusCheck: m.sql['ListingMapper.campusOf'] ?? 0,
  detail: m.sql['ListingMapper.findOne'] ?? 0,
})

async function measure(label, base) {
  const rounds = []
  for (let round = 1; round <= repeats; round++) {
    await internal(base, '/internal/metrics/reset', 'POST')
    const token = await login(base, 1)
    const afterLogin = statements(await internal(base, '/internal/metrics'))
    await run(base, token, warmup)
    await internal(base, '/internal/metrics/reset', 'POST')
    const result = await run(base, token, requests)
    const metrics = await internal(base, '/internal/metrics')
    rounds.push({ round, ...result, sql: { ...statements(metrics), loginPhase: afterLogin.login }, cache: metrics.cache })
    await call(base, '/api/v1/auth/logout', { token, body: {} })
    const s = rounds.at(-1)
    console.log(`${label} round ${round}: ${s.throughput} req/s p50=${s.p50}ms p95=${s.p95}ms p99=${s.p99}ms ` +
      `errors=${s.errors} | SQL detail=${s.sql.detail} campus=${s.sql.campusCheck} login=${s.sql.loginPhase} | ` +
      `cache hits=${s.cache.hits} null=${s.cache.nullHits} loads=${s.cache.loads}`)
  }
  return rounds
}

const report = {
  generatedAt: new Date().toISOString(),
  dataset: { listings: Number(sqlIds('SELECT COUNT(*) FROM listing')[0]), hotIds: hot.length, missingShare: 0.05 },
  load: { concurrency, requests, warmup, repeats, endpoint: 'GET /api/v1/listings/{id}' },
  note: 'Same heap, MySQL schema, Redis and request sequence. Core C also disables Outbox and uses an offline Search endpoint. The measured detail path never calls Search.',
  cacheOn: await measure('cache on ', PORTS.coreA),
  cacheOff: await measure('cache off', PORTS.coreC),
}
writeFileSync('.local/v06-load.json', JSON.stringify(report, null, 2))
for (const row of [...report.cacheOn, ...report.cacheOff]) {
  if (row.errors || row.sql.campusCheck !== requests) throw Error('Invalid load run: errors or missing campus checks')
}
if (report.cacheOff.some(row => row.sql.detail !== requests) ||
    report.cacheOn.some(row => row.sql.detail >= requests || !row.cache.hits))
  throw Error('SQL counts do not demonstrate cache effectiveness')
const avg = (rows, key) => rows.reduce((s, r) => s + (typeof key === 'function' ? key(r) : r[key]), 0) / rows.length
console.log(`summary: detail SQL per request on=${(avg(report.cacheOn, (r) => r.sql.detail) / requests).toFixed(4)} ` +
  `off=${(avg(report.cacheOff, (r) => r.sql.detail) / requests).toFixed(4)}; p95 on=${avg(report.cacheOn, 'p95').toFixed(2)}ms ` +
  `off=${avg(report.cacheOff, 'p95').toFixed(2)}ms. Raw data: .local/v06-load.json`)
