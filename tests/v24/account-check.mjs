// V0.24 account center against real Core + IM on throwaway MySQL/Redis. Run through infra/test-v24.ps1.
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'

const env = process.env
assert.equal(env.DB_USER, 'v24_user', 'Run through infra/test-v24.ps1')
const core = 'http://127.0.0.1:' + env.V24_CORE_PORT
const im = 'http://127.0.0.1:' + env.V24_IM_PORT
const sql = (q) => execFileSync('mysql', ['--no-defaults', '--protocol=TCP', '-h127.0.0.1', '-P' + env.V24_MYSQL_PORT,
  '-u' + env.DB_USER, 'starhub_demo', '--default-character-set=utf8mb4', '-N', '-B', '-e', q],
  { encoding: 'utf8', env: { ...env, MYSQL_PWD: env.DB_PASSWORD } }).trim()
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
let passed = 0
const ok = (what) => { passed++; console.log('  ok', what) }

async function call(path, { token, body, method, ip, base = core, status = 200, internal } = {}) {
  const h = { 'X-StarHub-Client': 'web' }
  if (body !== undefined) h['Content-Type'] = 'application/json'
  if (token) h.Authorization = 'Bearer ' + token
  if (ip) h['X-Forwarded-For'] = ip
  if (internal) { h['X-Internal-Key'] = env.STARHUB_INTERNAL_KEY; h['X-Operator-Id'] = String(internal) }
  const r = await fetch(base + path, { method: method ?? (body !== undefined ? 'POST' : 'GET'), headers: h,
    body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(20000) })
  const payload = await r.json().catch(() => ({}))
  assert.equal(r.status, status, `${method ?? (body ? 'POST' : 'GET')} ${path}: ${payload.message}`)
  return payload.data ?? payload
}
const login = (username, password, campusId, device = '电脑 · Edge', ip = '10.1.2.3', status = 200) =>
  call('/api/v1/auth/login', { body: { username, password, campusId, device }, ip, status })
const wx = (code, registrationCampus, status = 200) =>
  call('/api/v1/auth/wechat', { body: registrationCampus ? { code, registrationCampus } : { code }, status })

function mailCode(address, subject, after = 0) {
  const file = join(env.V24_MAIL_DIR, address + '.txt')
  if (!existsSync(file)) return null
  const mails = readFileSync(file, 'utf8').split('----\n').filter((m) => m.includes('SUBJECT ' + subject))
  if (mails.length <= after) return null
  return /验证码：(\d{6})/.exec(mails.at(-1))?.[1] ?? null
}
async function waitCode(address, subject, after = 0) {
  for (let i = 0; i < 50; i++) {
    const c = mailCode(address, subject, after)
    if (c) return c
    await sleep(100)
  }
  throw new Error('no mail ' + subject + ' for ' + address)
}
const mailCount = (address, subject) => {
  const file = join(env.V24_MAIL_DIR, address + '.txt')
  return existsSync(file) ? readFileSync(file, 'utf8').split('----\n').filter((m) => m.includes('SUBJECT ' + subject)).length : 0
}

// ---- 1. login history, devices and unusual sign-in -------------------------------------------------
console.log('== Login history, devices, unusual sign-in')
const pw1 = env.STARHUB_STUDENT1
let s1 = await login('student1', pw1, 1)
const devices = await call('/api/v1/me/sessions', { token: s1.accessToken })
assert.equal(devices[0].method, 'PASSWORD')
assert.equal(devices[0].network, '10.1.*.*', 'masked forwarded address, never the full IP')
ok('a session records method PASSWORD and the masked network 10.1.*.*')
for (let i = 0; i < 5; i++) await login('student1', 'wrong-' + i, 1, '手机网页', '61.9.9.9', 401)
await login('student1', pw1, 2, '手机网页', '61.9.9.9', 401)
const s1b = await login('student1', pw1, 1, '手机网页', '61.9.1.1')
let history = await call('/api/v1/me/logins?limit=10', { token: s1b.accessToken })
assert.equal(history.items[0].risk, 'UNUSUAL')
assert.deepEqual(history.items.slice(1, 7).map((e) => e.reason), ['WRONG_CAMPUS', 'BAD_PASSWORD', 'BAD_PASSWORD', 'BAD_PASSWORD', 'BAD_PASSWORD', 'BAD_PASSWORD'])
assert.equal(history.items.at(-1).risk, 'NEW_DEVICE')
const sec = (await call('/api/v1/me/notifications?kind=SECURITY', { token: s1b.accessToken })).items.map((n) => n.title)
assert.deepEqual(sec, ['异常登录提醒', '账号在新设备登录'])
ok('5 wrong passwords then a new device on a new network -> UNUSUAL, one "异常登录提醒" notice')
await login('student1', pw1, 1, '电脑 · Edge', '10.1.7.7')
assert.equal((await call('/api/v1/me/notifications?kind=SECURITY', { token: s1b.accessToken })).items.length, 2)
ok('a known device on a known network signs in quietly (no new notice)')
assert.equal((await call('/api/v1/me/sessions/revoke-others', { token: s1b.accessToken, body: {} })).ended, 2)
await call('/api/v1/me/account', { token: s1.accessToken, status: 401 })
s1 = s1b
ok('"sign out other devices" ends the other 2 sessions; their tokens stop working at once')

// ---- 2. profile, privacy, homepage --------------------------------------------------------------
console.log('== Profile, privacy, homepage')
let me = await call('/api/v1/me/profile', { token: s1.accessToken, method: 'PUT',
  body: { nickname: '小林', bio: '大二 · 摄影社', gender: 'FEMALE', avatarId: null } })
assert.equal(me.nickname, '小林')
assert.equal((await call('/api/v1/me', { token: s1.accessToken })).nickname, '小林')
await call('/api/v1/me/profile', { token: s1.accessToken, method: 'PUT', body: { nickname: 'x'.repeat(21) }, status: 400 })
const s3 = await login('student3', env.STARHUB_STUDENT3, 1)
const s2 = await login('student2', env.STARHUB_STUDENT2, 2)
let page = await call('/api/v1/users/1', { token: s3.accessToken })
assert.equal(page.bio, '大二 · 摄影社')
assert.equal(page.gender, 'UNKNOWN', 'gender hidden by default')
assert.equal((await call('/api/v1/users/1', { token: s2.accessToken })).limited, true, 'other campus, default CAMPUS visibility')
const seller = await call('/api/v1/users/3', { token: s1.accessToken })
assert.ok(seller.listings.length >= 8, 'same-campus homepage lists ON_SALE items')
await call('/api/v1/me/privacy', { token: s1.accessToken, method: 'PUT',
  body: { profileVisibility: 'PUBLIC', showListings: true, showGender: true, loginAlertEmail: true } })
page = await call('/api/v1/users/1', { token: s2.accessToken })
assert.equal(page.limited, false)
assert.equal(page.gender, 'FEMALE')
await call('/api/v1/users/999999', { token: s1.accessToken, status: 404 })
ok('profile edits show in /me; CAMPUS default limits the other campus; PUBLIC + showGender opens it')

// ---- 3. email binding and password recovery -----------------------------------------------------
console.log('== Email binding and password recovery')
const mail1 = 'lin.v24@campus.test'
await call('/api/v1/me/email/code', { token: s1.accessToken, body: { email: mail1, password: 'nope' }, status: 403 })
const sent = await call('/api/v1/me/email/code', { token: s1.accessToken, body: { email: mail1.toUpperCase(), password: pw1 } })
assert.equal(sent.sentTo, 'l***4@campus.test')
await call('/api/v1/me/email/code', { token: s1.accessToken, body: { email: mail1, password: pw1 }, status: 429 })
const bindCode = await waitCode(mail1, '星集邮箱验证码')
await call('/api/v1/me/email/verify', { token: s1.accessToken, body: { code: bindCode === '000000' ? '111111' : '000000' }, status: 400 })
me = await call('/api/v1/me/email/verify', { token: s1.accessToken, body: { code: bindCode } })
assert.equal(me.email.address, 'l***4@campus.test')
assert.equal(sql("SELECT email FROM user_email WHERE user_id=1"), mail1)
await call('/api/v1/me/email/code', { token: s3.accessToken, body: { email: mail1, password: env.STARHUB_STUDENT3 }, status: 409 })
ok('email code needs the password, has a 60 s cooldown, a wrong code fails, one address per account')

await call('/api/v1/auth/password/forgot', { body: { username: 'student1', email: 'someone@campus.test' } })
await call('/api/v1/auth/password/forgot', { body: { username: 'ghost', email: mail1 } })
await sleep(500)
assert.equal(mailCount(mail1, '星集找回密码验证码'), 0, 'a wrong pair sends nothing')
const answer = await call('/api/v1/auth/password/forgot', { body: { username: 'student1', email: mail1 } })
assert.match(answer.message, /如果账号与邮箱匹配/)
const resetCode = await waitCode(mail1, '星集找回密码验证码')
await call('/api/v1/auth/password/reset', { body: { username: 'student1', email: mail1, code: resetCode, password: 'short' }, status: 400 })
const newPw = 'Lake-2026-v24'
await call('/api/v1/auth/password/reset', { body: { username: 'student1', email: mail1, code: resetCode, password: newPw } })
await call('/api/v1/me/account', { token: s1.accessToken, status: 401 })
await login('student1', pw1, 1, '电脑 · Edge', '10.1.2.3', 401)
s1 = await login('student1', newPw, 1, '电脑 · Edge', '10.1.2.3')
await call('/api/v1/auth/password/reset', { body: { username: 'student1', email: mail1, code: resetCode, password: 'Again-2026' }, status: 400 })
ok('forgot password answers the same for any pair, the code resets once, every old session ends')

// ---- 4. WeChat account: set username + password, unbind; rebind on another account ----------------
console.log('== WeChat credentials, unbind and rebind')
const created = await wx('a-1', 1)
const wxToken = created.grant.accessToken
let acc = await call('/api/v1/me/account', { token: wxToken })
assert.equal(acc.passwordSet, false)
assert.equal(acc.usernameEditable, true)
assert.match(acc.username, /^wx_/)
await call('/api/v1/me/wechat/unbind', { token: wxToken, body: { password: 'x' }, status: 409 })
await call('/api/v1/me/password', { token: wxToken, body: { wechatCode: 'b-9', password: 'Pine-2026-v24' }, status: 403 })
await call('/api/v1/me/password', { token: wxToken, body: { wechatCode: 'a-2', password: 'Pine-2026-v24', username: 'student3' }, status: 409 })
acc = await call('/api/v1/me/password', { token: wxToken, body: { wechatCode: 'a-3', password: 'Pine-2026-v24', username: 'v24_lin' } })
assert.equal(acc.username, 'v24_lin')
assert.equal(acc.passwordSet, true)
const lin = await login('v24_lin', 'Pine-2026-v24', 1)
acc = await call('/api/v1/me/wechat/unbind', { token: lin.accessToken, body: { password: 'Pine-2026-v24' } })
assert.equal(acc.wechat.bound, false)
assert.equal((await wx('a-4')).needsRegistration, true, 'the WeChat is free again')
ok('a WeChat-created account sets a username and password (WeChat proof), then can unbind')

const bind = (code, replace, status) => call('/api/v1/me/wechat', { token: s2.accessToken,
  body: { code, password: env.STARHUB_STUDENT2, replace }, status })
await bind('b-1', false, 200)
await bind('c-1', false, 409)
await bind('c-2', true, 200)
assert.equal((await wx('b-2')).needsRegistration, true)
assert.equal((await wx('c-3')).grant.user.id, '2')
const s2titles = (await call('/api/v1/me/notifications?kind=SECURITY', { token: s2.accessToken })).items.map((n) => n.title)
assert.ok(s2titles.includes('已换绑微信'))
ok('rebind swaps the account to the current WeChat; the old WeChat no longer signs in')

// ---- 5. block list (Core and IM) ----------------------------------------------------------------
console.log('== Block list')
await call('/api/v1/me/blocks/1', { token: s3.accessToken, method: 'PUT' })
await call('/api/v1/me/blocks/1', { token: s3.accessToken, method: 'PUT' })
const blocks = await call('/api/v1/me/blocks', { token: s3.accessToken })
assert.deepEqual(blocks.map((b) => b.userId), ['1'])
assert.equal(blocks[0].name, '小林')
await call('/api/v1/users/3', { token: s1.accessToken, status: 404 })
const refused = await call('/api/v1/conversations', { base: im, token: s1.accessToken, body: { listingId: '101' }, status: 403 })
assert.match(JSON.stringify(refused), /BLOCKED|拉黑/)
await call('/api/v1/me/blocks/1', { token: s3.accessToken, method: 'DELETE' })
const conv = await call('/api/v1/conversations', { base: im, token: s1.accessToken, body: { listingId: '101' } })
await call(`/api/v1/conversations/${conv.id}/messages`, { base: im, token: s1.accessToken,
  body: { clientMsgId: 'v24msg0001', type: 'TEXT', body: '还在吗？' } })
await call('/api/v1/me/blocks/1', { token: s3.accessToken, method: 'PUT' })
await call(`/api/v1/conversations/${conv.id}/messages`, { base: im, token: s1.accessToken,
  body: { clientMsgId: 'v24msg0002', type: 'TEXT', body: '在吗' }, status: 403 })
await call(`/api/v1/conversations/${conv.id}/messages`, { base: im, token: s3.accessToken,
  body: { clientMsgId: 'v24msg0003', type: 'TEXT', body: '在' }, status: 403 })
await call('/api/v1/me/blocks/3', { token: s3.accessToken, method: 'PUT', status: 400 })
ok('blocking hides the homepage and IM refuses new conversations and messages in both directions')

// ---- 6. platform user management (internal API used by RuoYi) -------------------------------------
console.log('== Platform user management')
const list = await call('/internal/admin/users?q=v24_&state=ACTIVE', { internal: 7 })
assert.equal(list.total, 1)
assert.equal(list.items[0].username, 'v24_lin')
await call('/internal/admin/users/2/disable', { internal: 7, body: { reason: 'x' }, status: 400 })
let d = await call('/internal/admin/users/2/disable', { internal: 7, body: { reason: '发布违规广告' } })
assert.equal(d.account.state, 'DISABLED')
await call('/api/v1/me/account', { token: s2.accessToken, status: 401 })
const refusedLogin = await call('/api/v1/auth/login', { body: { username: 'student2', password: env.STARHUB_STUDENT2, campusId: 2 }, status: 403 })
assert.match(JSON.stringify(refusedLogin), /发布违规广告/)
await wx('c-4', undefined, 403)
d = await call('/internal/admin/users/2/enable', { internal: 8, body: { reason: '申诉通过' } })
assert.deepEqual(d.audits.map((a) => a.action), ['ENABLE', 'DISABLE'])
assert.ok(d.logins.some((e) => e.reason === 'DISABLED'))
await login('student2', env.STARHUB_STUDENT2, 2)
await call('/internal/admin/users/2/disable', { body: { reason: '无内部凭证' }, status: 403 })
ok('disable signs out everywhere and blocks password + WeChat sign-in with the reason; enable restores; audited')

// ---- 7. self-service deletion -------------------------------------------------------------------
console.log('== Self-service deletion')
const check3 = await call('/api/v1/me/deletion', { token: s3.accessToken })
assert.ok(check3.blockers.some((b) => b.includes('在售')))
await call('/api/v1/me/deletion', { token: s3.accessToken, body: { password: env.STARHUB_STUDENT3, confirm: '注销' }, status: 409 })
await call('/api/v1/me/deletion', { token: lin.accessToken, body: { password: 'Pine-2026-v24', confirm: '删除' }, status: 400 })
acc = await call('/api/v1/me/deletion', { token: lin.accessToken, body: { password: 'Pine-2026-v24', confirm: '注销' } })
assert.ok(Date.parse(acc.deleteAfter) > Date.now() + 6 * 86400_000)
acc = await call('/api/v1/me/deletion/cancel', { token: lin.accessToken, body: {} })
assert.equal(acc.deleteAfter, null)
await call('/api/v1/me/deletion', { token: lin.accessToken, body: { password: 'Pine-2026-v24', confirm: '注销' } })
const linId = (await call('/api/v1/me', { token: lin.accessToken })).id
sql(`UPDATE student_account SET delete_after=TIMESTAMPADD(SECOND,-5,UTC_TIMESTAMP(3)) WHERE user_id=${linId}`)
for (let i = 0; i < 40 && sql(`SELECT state FROM student_account WHERE user_id=${linId}`) !== 'DELETED'; i++) await sleep(250)
assert.equal(sql(`SELECT state FROM student_account WHERE user_id=${linId}`), 'DELETED')
assert.equal(sql(`SELECT username FROM student_account WHERE user_id=${linId}`), 'del_' + BigInt(linId).toString(36))
await call('/api/v1/me/account', { token: lin.accessToken, status: 401 })
await login('v24_lin', 'Pine-2026-v24', 1, '电脑 · Edge', '10.1.2.3', 401)
assert.equal(sql(`SELECT COUNT(*) FROM login_history WHERE user_id=${linId}`), '0')
ok('deletion waits for open listings, can be cancelled, then the job anonymizes and signs out')

console.log(`PASS: ${passed} account-center checks`)
