// V0.8 functional checks: merchant redemption, student vouchers, gateway rate limits.
//   node tests/v08/merchant-check.mjs functional
//   node tests/v08/merchant-check.mjs rollback-start   (marketing a runs with fault.fail-redemption=true)
//   node tests/v08/merchant-check.mjs rollback-finish  (after a normal restart)
//   node tests/v08/merchant-check.mjs logs             (no usable code in any test log)
import assert from 'node:assert/strict'
import { createHmac } from 'node:crypto'
import {
  MASKED, PORTS, call, campaign, claim, codesInLogs, env, loadState, num, ok, redeem, remember, sleep, sql, student,
  testUser, voucherFor, warm, xff,
} from './lib.mjs'

const G = PORTS.gateway
const phase = process.argv[2]
const uuid = () => crypto.randomUUID()

async function functional() {
  const [one, two, three] = [await student(1), await student(2), await student(3)]
  const codes = []

  // Identity: only staff of a shop see the merchant API; the shop comes from the server.
  assert.equal((await call(G, '/api/v1/merchant/me')).status, 401)
  assert.equal((await call(G, '/api/v1/merchant/me', { token: one })).status, 403)
  const me3 = await call(G, '/api/v1/merchant/me', { token: three })
  assert.deepEqual(me3.data.shops.map((s) => s.shopId), ['1'])
  const me2 = await call(G, '/api/v1/merchant/me', { token: two })
  assert.deepEqual(me2.data.shops.map((s) => s.shopId), ['2'])
  const forged = await call(G, '/api/v1/merchant/me', { headers: { 'X-User-Id': '3' } })
  assert.equal(forged.status, 401, 'identity headers from the client are ignored')
  ok('merchant identity: 401 anonymous, 403 student, staff see only their own shop, forged headers ignored')

  // Student vouchers: masked in lists and results, the usable code only from the owner endpoint.
  const c = await campaign(PORTS.a, { total: 6, title: 'V0.8 核销功能' })
  await warm(PORTS.a, c.id)
  const v1 = await voucherFor(G, c.id, one)
  codes.push(v1.code)
  const list = await call(G, '/api/v1/marketing/me/vouchers', { token: one })
  const row = list.data.find((v) => v.id === v1.voucherId)
  assert.match(row.code, MASKED)
  assert.equal(row.status, 'AVAILABLE')
  assert.equal(row.shopName, '湖畔咖啡')
  assert.ok(!list.raw.includes(v1.code), 'list never carries a usable code')
  const peek = await call(G, `/api/v1/marketing/me/vouchers/${v1.voucherId}/code`, { token: three })
  assert.equal(peek.status, 404, 'another student cannot reveal the code')
  ok('voucher list masked (AB••••••••YZ) with shop, validity and status; code revealed only to its owner')

  // Preview: the right shop sees it; other shops and unknown codes get the same 404.
  const preview = await call(G, '/api/v1/merchant/vouchers/preview', { token: three, body: { shopId: 1, code: v1.code.toLowerCase().replace(/(.{4})/g, '$1-') } })
  assert.equal(preview.status, 200, JSON.stringify(preview.body))
  assert.equal(preview.data.status, 'AVAILABLE')
  assert.match(preview.data.code, MASKED)
  const foreign = await call(G, '/api/v1/merchant/vouchers/preview', { token: two, body: { shopId: 2, code: v1.code } })
  const unknown = await call(G, '/api/v1/merchant/vouchers/preview', { token: two, body: { shopId: 2, code: 'ZZZZZZZZZZZZ' } })
  assert.equal(foreign.status, 404)
  assert.equal(unknown.status, 404)
  assert.equal(foreign.body.message, unknown.body.message, 'no hint that the code exists elsewhere')
  const notMember = await call(G, '/api/v1/merchant/vouchers/preview', { token: two, body: { shopId: 1, code: v1.code } })
  assert.equal(notMember.status, 403, 'staff of shop 2 cannot act for shop 1')
  ok('preview normalizes input; other shop and unknown code are the same 404; non-member 403')

  // Redeem: key required, cross-shop refused, same key in parallel → one redemption.
  assert.equal((await redeem(G, three, 1, v1.code)).data.reason, 'INVALID_KEY')
  assert.equal((await redeem(G, three, 1, 'abc', uuid())).data.reason, 'INVALID_CODE')
  const cross = await redeem(G, two, 2, v1.code, uuid())
  assert.equal(cross.status, 404, 'cross-shop redemption')
  const key = 'r-' + uuid()
  const same = await Promise.all(Array.from({ length: 8 }, (_, i) => redeem(i % 2 ? PORTS.a : PORTS.b, three, 1, v1.code, key)))
  assert.ok(same.every((r) => r.status === 200), JSON.stringify(same.map((r) => r.status)))
  assert.equal(new Set(same.map((r) => r.data.redemptionId)).size, 1, 'same key → one redemption')
  assert.equal(same.filter((r) => !r.data.replayed).length, 1, 'exactly one original, the rest replays')
  const first = same.find((r) => !r.data.replayed).data
  assert.match(first.code, MASKED)
  assert.match(first.redeemedAtLocal, /^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d$/)
  assert.equal(first.timezone, 'Asia/Shanghai')
  assert.equal(num(`SELECT COUNT(*) FROM voucher_redemption WHERE voucher_id=${v1.voucherId}`), 1)
  assert.equal(sql(`SELECT state FROM voucher WHERE id=${v1.voucherId}`), 'REDEEMED')
  // Stored in UTC: within two minutes of the database's UTC clock.
  assert.ok(num(`SELECT ABS(TIMESTAMPDIFF(SECOND, redeemed_at, UTC_TIMESTAMP())) FROM voucher WHERE id=${v1.voucherId}`) < 120)
  const again = await redeem(G, three, 1, v1.code, 'r-' + uuid())
  assert.equal(again.status, 409)
  assert.equal(again.data.reason, 'ALREADY_REDEEMED')
  assert.equal(again.data.voucher.status, 'REDEEMED')
  ok('8 same-key redemptions on two instances → 1 redemption + 7 replays; new key → ALREADY_REDEEMED; UTC stored, shop time shown')

  // A key bound to one voucher cannot be reused for another.
  const other = await campaign(PORTS.a, { total: 2, title: 'V0.8 键复用' })
  await warm(PORTS.a, other.id)
  const v3 = await voucherFor(G, other.id, one)
  codes.push(v3.code)
  const reused = await redeem(G, three, 1, v3.code, key)
  assert.equal(reused.status, 409)
  assert.equal(reused.data.reason, 'KEY_REUSED')
  assert.equal(sql(`SELECT state FROM voucher WHERE id=${v3.voucherId}`), 'ISSUED')
  const owner = await call(G, `/api/v1/marketing/me/vouchers/${v1.voucherId}/code`, { token: one })
  assert.equal(owner.status, 409, 'a redeemed code is no longer shown')
  const mine = await call(G, '/api/v1/marketing/me/vouchers', { token: one })
  assert.equal(mine.data.find((v) => v.id === v1.voucherId).status, 'REDEEMED')
  ok('same key + other code → KEY_REUSED and nothing changes; redeemed voucher shows 已核销, code hidden')

  // Validity: redeemable after the campaign ended while the voucher is valid; refused once expired.
  const brief = await campaign(PORTS.a, { total: 3, startIn: -1000, length: 9000, voucherFor: 10000, title: 'V0.8 有效期' })
  await warm(PORTS.a, brief.id)
  const early = await voucherFor(G, brief.id, one)
  const late = await voucherFor(G, brief.id, three)
  codes.push(early.code, late.code)
  const remainingBefore = num(`SELECT remaining FROM campaign WHERE id=${brief.id}`)
  // Wait by the database's UTC clock, the one the service compares against.
  await sleep(Math.max(0, num(`SELECT TIMESTAMPDIFF(MICROSECOND, UTC_TIMESTAMP(3), end_at) DIV 1000 FROM campaign WHERE id=${brief.id}`)) + 800)
  const afterEnd = await redeem(G, three, 1, early.code, 'r-' + uuid())
  assert.equal(afterEnd.status, 200, 'campaign ended, voucher still valid: ' + JSON.stringify(afterEnd.body))
  await sleep(Math.max(0, num(`SELECT TIMESTAMPDIFF(MICROSECOND, UTC_TIMESTAMP(3), expires_at) DIV 1000 FROM voucher WHERE id=${late.voucherId}`)) + 800)
  const expired = await redeem(G, three, 1, late.code, 'r-' + uuid())
  assert.equal(expired.status, 409)
  assert.equal(expired.data.reason, 'EXPIRED')
  const expiredRow = (await call(G, '/api/v1/marketing/me/vouchers', { token: three })).data.find((v) => v.id === late.voucherId)
  assert.equal(expiredRow.status, 'EXPIRED')
  assert.equal(num(`SELECT remaining FROM campaign WHERE id=${brief.id}`), remainingBefore, 'redemption and expiry never return stock')
  ok('redeemed after the campaign ended; expired voucher refused and shown 已过期; stock unchanged')

  // History: masked, shop-scoped.
  const history = await call(G, '/api/v1/merchant/redemptions?shopId=1&limit=10', { token: three })
  assert.ok(history.data.length >= 2)
  assert.ok(history.data.every((h) => MASKED.test(h.code)))
  assert.equal((await call(G, '/api/v1/merchant/redemptions?shopId=1', { token: two })).status, 403)
  ok('redemption history masked and limited to the staff member’s shop')

  // Gateway limits: 429 with Retry-After and the unified body; budgets are per user, not global.
  const burst = await Promise.all(Array.from({ length: 16 }, () =>
    call(G, '/api/v1/merchant/vouchers/preview', { token: three, body: { shopId: 1, code: 'ZZZZZZZZZZZZ' }, ip: xff(70001) })))
  const limited = burst.filter((r) => r.status === 429)
  assert.ok(limited.length > 0, 'redeem-user limit: ' + JSON.stringify(burst.map((r) => r.status)))
  const l = limited[0]
  assert.ok(l.retryAfter >= 1, 'Retry-After header')
  assert.equal(l.body.code, 429)
  assert.equal(l.body.data.reason, 'RATE_LIMITED')
  assert.equal(typeof l.body.requestId, 'string')
  assert.ok(['redeem-user', 'redeem-ip'].includes(l.body.data.rule))
  const unaffected = await call(G, '/api/v1/merchant/me', { token: two, ip: xff(70002) })
  assert.equal(unaffected.status, 200, 'another staff member is not limited')
  const tight = await campaign(PORTS.a, { total: 50, title: 'V0.8 领取限流' })
  await warm(PORTS.a, tight.id)
  const claims = []
  for (let i = 0; i < 9; i++) claims.push(await claim(G, tight.id, one, 'lim-' + uuid(), xff(70003)))
  assert.ok(claims.some((r) => r.status === 429), 'claim-user limit ' + JSON.stringify(claims.map((r) => r.status)))
  assert.equal(claims.filter((r) => r.status === 202).length, 1, 'one place per user regardless of limits')
  ok(`gateway: ${limited.length}/16 previews and some claims → 429 + Retry-After ${l.retryAfter}s + {code,message,data.reason,requestId}; other users unaffected`)

  // QA additions: disabled staff (never active, and switched off mid-session), expired or foreign-signed tokens.
  const lastStaff = num('SELECT MAX(user_id) FROM shop_member WHERE shop_id=1 AND user_id>100000')
  const spare = lastStaff + 1
  sql(`INSERT INTO shop_member(shop_id,user_id,role,state,created_at,updated_at) VALUES (1,${spare},'STAFF','DISABLED',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))`)
  const disabled = await testUser(spare)
  assert.equal((await call(G, '/api/v1/merchant/me', { token: disabled, ip: xff(70010) })).status, 403, 'disabled member has no shop')
  assert.equal((await call(G, '/api/v1/merchant/vouchers/preview', { token: disabled, ip: xff(70010), body: { shopId: 1, code: 'ZZZZZZZZZZZZ' } })).status, 403)
  assert.equal((await redeem(G, disabled, 1, early.code, 'dis-' + uuid(), xff(70010))).status, 403, 'disabled member cannot redeem')
  const live = await testUser(lastStaff)
  const asMember = await call(G, '/api/v1/merchant/vouchers/preview', { token: live, ip: xff(70011), body: { shopId: 1, code: 'ZZZZZZZZZZZZ' } })
  assert.equal(asMember.status, 404, 'active staff: unknown code')
  sql(`UPDATE shop_member SET state='DISABLED',updated_at=UTC_TIMESTAMP(3) WHERE shop_id=1 AND user_id=${lastStaff}`)
  try {
    const off = await call(G, '/api/v1/merchant/vouchers/preview', { token: live, ip: xff(70011), body: { shopId: 1, code: 'ZZZZZZZZZZZZ' } })
    assert.equal(off.status, 403, 'membership switched off mid-session applies at once')
    assert.equal((await redeem(G, live, 1, 'ZZZZZZZZZZZZ', 'off-' + uuid(), xff(70011))).status, 403)
  } finally {
    sql(`UPDATE shop_member SET state='ACTIVE',updated_at=UTC_TIMESTAMP(3) WHERE shop_id=1 AND user_id=${lastStaff}`)
  }
  await sleep(2500) // let student3's redeem-user bucket (drained by the 429 burst above) refill
  const [h, p] = three.split('.')
  const payload = JSON.parse(Buffer.from(p, 'base64url').toString('utf8'))
  const sign = (payload, secret) => {
    const body = h + '.' + Buffer.from(JSON.stringify(payload)).toString('base64url')
    return body + '.' + createHmac('sha256', Buffer.from(secret, 'utf8')).update(body).digest('base64url')
  }
  const expiredToken = sign({ ...payload, exp: Math.floor(Date.now() / 1000) - 5 }, env.STARHUB_JWT_KEY)
  assert.equal((await call(G, '/api/v1/merchant/me', { token: expiredToken })).status, 401, 'expired access token')
  assert.equal((await redeem(G, expiredToken, 1, early.code, 'exp-' + uuid())).status, 401)
  const foreignToken = sign({ ...payload, exp: Math.floor(Date.now() / 1000) + 600 }, 'not-the-key-' + uuid())
  assert.equal((await call(G, '/api/v1/merchant/me', { token: foreignToken })).status, 401, 'token signed with another key')
  assert.equal((await call(G, '/api/v1/merchant/me', { token: sign({ ...payload }, env.STARHUB_JWT_KEY) })).status, 200, 're-signed valid token still works (control)')
  for (const t of [disabled, live]) await call(G, '/api/v1/auth/logout', { method: 'POST', token: t })
  ok('disabled staff 403 (never active and switched off mid-session); expired and foreign-signed tokens 401')

  // Logged-out staff are refused.
  await call(G, '/api/v1/auth/logout', { method: 'POST', token: three })
  assert.equal((await call(G, '/api/v1/merchant/me', { token: three })).status, 401)
  for (const t of [one, two]) await call(G, '/api/v1/auth/logout', { method: 'POST', token: t })
  ok('a logged-out staff session is refused')
  remember('codes', [...(loadState().codes ?? []), ...codes])
}

async function rollbackStart() {
  const one = await student(1), three = await student(3)
  const c = await campaign(PORTS.b, { total: 2, title: 'V0.8 核销回滚' })
  await warm(PORTS.b, c.id)
  const v = await voucherFor(PORTS.b, c.id, one)
  const key = 'rb-' + uuid()
  // Instance a has fault.fail-redemption=true: the record insert fails after the voucher update.
  const failed = await redeem(PORTS.a, three, 1, v.code, key)
  assert.ok(failed.status >= 500, 'injected failure: ' + JSON.stringify(failed.body))
  assert.equal(sql(`SELECT state FROM voucher WHERE id=${v.voucherId}`), 'ISSUED', 'voucher update rolled back')
  assert.equal(num(`SELECT COUNT(*) FROM voucher_redemption WHERE voucher_id=${v.voucherId}`), 0)
  assert.equal(num(`SELECT COUNT(*) FROM redeem_key WHERE redemption_id IS NOT NULL AND staff_user_id=3 AND key_hash=SHA2('${key}',256)`), 0)
  ok('record write fails → voucher stays ISSUED, no redemption row, no stored key result')
  remember('rollback', { voucherId: v.voucherId, code: v.code, key })
  remember('codes', [...(loadState().codes ?? []), v.code])
}

async function rollbackFinish() {
  const { voucherId, code, key } = loadState().rollback
  const three = await student(3)
  const retried = await redeem(PORTS.a, three, 1, code, key)
  assert.equal(retried.status, 200, 'retry with the same key after the fault: ' + JSON.stringify(retried.body))
  assert.equal(retried.data.replayed, false)
  assert.equal(sql(`SELECT state FROM voucher WHERE id=${voucherId}`), 'REDEEMED')
  assert.equal(num(`SELECT COUNT(*) FROM voucher_redemption WHERE voucher_id=${voucherId}`), 1)
  ok('same key after restart redeems once; exactly one redemption row')
}

function logs() {
  const codes = loadState().codes ?? []
  assert.ok(codes.length > 0, 'codes recorded by the functional phase')
  const hits = codesInLogs(codes)
  assert.deepEqual(hits, [], 'usable codes found in logs')
  ok(`${codes.length} usable codes checked: none in any .local/v08-*.log`)
}

try {
  if (phase === 'functional') await functional()
  else if (phase === 'rollback-start') await rollbackStart()
  else if (phase === 'rollback-finish') await rollbackFinish()
  else if (phase === 'logs') logs()
  else throw Error('Unknown phase ' + phase)
} catch (error) {
  console.error(error)
  process.exit(1)
}
