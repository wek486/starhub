// V0.14 acceptance (run by infra/test-v14.ps1): QR sign-in, device removal closing the chat socket and
// catch-up after signing in again, the notification center, gateway limits and the log scan.
// Talks only to the test ports (core 8120, IM 8144, gateway 8088, Redis 16388) and the test schemas.
// Modes: qr, kick, notices, limits, logs.
import { execFileSync } from 'node:child_process'
import { appendFileSync, existsSync, readFileSync } from 'node:fs'
import assert from 'node:assert/strict'

const env = process.env
assert.match(env.DB_USER ?? '', /^shv14[a-f0-9]{16}$/, 'Run through infra/test-v14.ps1')
const core = 'http://127.0.0.1:8120'
const im = 'http://127.0.0.1:8144'
const gw = 'http://127.0.0.1:8088'
const TTL = Number(env.V14_QR_TTL ?? 6)
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const ok = (label) => console.log('  ✓ ' + label)
const counts = (codes) => codes.reduce((m, c) => ({ ...m, [c]: (m[c] || 0) + 1 }), {})
const key = () => crypto.randomUUID()
// Every QR value the run sees; the log scan proves none of them reached a service log.
const remember = (...values) => appendFileSync('.local/v14-values.txt', values.join('\n') + '\n')
const sql = (q) => execFileSync('mysql', ['--no-defaults', '--protocol=TCP', '-h127.0.0.1', '-P13306', '-u' + env.DB_USER, env.DB_USER,
  '--default-character-set=utf8mb4', '-N', '-B', '-e', q], { encoding: 'utf8', env: { ...env, MYSQL_PWD: env.DB_PASSWORD } }).trim()
const redis = (...args) => execFileSync('redis-cli', ['-p', '16388', '--raw', ...args], { encoding: 'utf8' }).trim()

async function call(base, path, { token, method, body, headers = {}, cookie } = {}) {
  const h = { 'X-StarHub-Client': 'web', ...headers }
  if (body !== undefined) h['Content-Type'] = 'application/json'
  if (token) h.Authorization = 'Bearer ' + token
  if (cookie) h.Cookie = cookie
  const r = await fetch(base + path, { method: method ?? (body !== undefined ? 'POST' : 'GET'), headers: h,
    body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(20000) })
  const raw = await r.text()
  let json = null
  try { json = JSON.parse(raw) } catch {}
  const set = r.headers.get('set-cookie') ?? ''
  return { status: r.status, data: json?.data, message: json?.message, raw, cookie: /sh_refresh=([^;]*)/.exec(set)?.[0] ?? '' }
}
async function login(username, campusId = 1, password = env.STARHUB_STUDENT1, device = 'v14') {
  for (let i = 0; i < 6; i++) {
    const r = await call(core, '/api/v1/auth/login', { body: { username, password, campusId, device } })
    if (r.status === 200) {
      const sessions = await call(core, '/api/v1/me/sessions', { token: r.data.accessToken })
      return { token: r.data.accessToken, id: r.data.user.id, name: username, cookie: r.cookie,
        sid: sessions.data.find((s) => s.current).sid }
    }
    await sleep(500)
  }
  throw Error('login failed ' + username)
}
const user = (id, device) => login('v14u' + id, id > 500900 ? 2 : 1, env.STARHUB_STUDENT1, device)
const student = (n) => login('student' + n, n === 2 ? 2 : 1, env['STARHUB_STUDENT' + n])

// ---- QR helpers --------------------------------------------------------------------------------
const qrStart = (device, base = core) => call(base, '/api/v1/auth/qr', { body: device === undefined ? {} : { device } })
const qrPoll = (t, base = core) => call(base, '/api/v1/auth/qr/poll', { body: { code: t.code, secret: t.secret } })
const qrScan = (s, code, base = core) => call(base, '/api/v1/auth/qr/scan', { token: s.token, body: { code } })
const qrConfirm = (s, code, approve = true) => call(core, '/api/v1/auth/qr/confirm', { token: s.token, body: { code, approve } })
async function ticket(device) {
  const r = await qrStart(device)
  assert.equal(r.status, 200, r.raw)
  remember(r.data.code, r.data.secret)
  return r.data
}
/** A full QR sign-in confirmed by `phone`. Returns the new session like login(). */
async function qrLogin(phone, device = 'Windows · 星集桌面') {
  const t = await ticket(device)
  assert.equal((await qrScan(phone, t.code)).status, 200)
  assert.equal((await qrConfirm(phone, t.code)).status, 200)
  const r = await qrPoll(t)
  assert.equal(r.status, 200, r.raw)
  assert.equal(r.data.state, 'CONFIRMED')
  const sessions = await call(core, '/api/v1/me/sessions', { token: r.data.grant.accessToken })
  return { token: r.data.grant.accessToken, id: r.data.grant.user.id, cookie: r.cookie, name: phone.name,
    sid: sessions.data.find((s) => s.current).sid }
}
const notices = (s, q = '') => call(core, '/api/v1/me/notifications' + q, { token: s.token })

async function qr() {
  console.log('== QR sign-in: states, single use, expiry, decline, other accounts, secrets')
  const phone = await user(500001, '微信小程序')
  const other = await user(500002, '微信小程序')

  // Formats and authentication.
  for (const body of [{ code: 'x', secret: 'y' }, { code: 'A'.repeat(32), secret: 'a'.repeat(64) }, {}])
    assert.equal((await call(core, '/api/v1/auth/qr/poll', { body })).status, 400, 'bad poll ' + JSON.stringify(body))
  assert.equal((await call(core, '/api/v1/auth/qr/scan', { body: { code: 'a'.repeat(32) } })).status, 401, 'scan needs a session')
  assert.equal((await call(core, '/api/v1/auth/qr/confirm', { body: { code: 'a'.repeat(32), approve: true } })).status, 401)
  assert.equal((await call(core, '/api/v1/auth/qr', { body: {}, headers: { 'X-StarHub-Client': 'other' } })).status, 403, 'client header')
  assert.equal((await qrScan(phone, 'a'.repeat(32))).status, 410, 'unknown code')
  ok('malformed codes 400, scan/confirm need a session, writes need the client header, unknown code 410')

  // Happy path, with the scanner's name masked for the desktop.
  const t = await ticket('Windows · 星集桌面')
  assert.equal(t.code.length, 32)
  assert.equal(t.secret.length, 64)
  assert.equal(t.expiresIn, TTL)
  assert.deepEqual((await qrPoll(t)).data, { state: 'PENDING', scannedBy: null, grant: null })
  assert.equal((await qrPoll({ code: t.code, secret: 'f'.repeat(64) })).status, 410, 'wrong secret looks expired')
  assert.equal((await qrConfirm(phone, t.code)).status, 409, 'confirm before scan')
  const scanned = await qrScan(phone, t.code)
  assert.equal(scanned.status, 200, scanned.raw)
  assert.equal(scanned.data.device, 'Windows · 星集桌面')
  assert.equal((await qrScan(phone, t.code)).status, 200, 'same phone may scan again')
  assert.equal((await qrScan(other, t.code)).status, 409, 'another account cannot take it')
  assert.equal((await qrConfirm(other, t.code)).status, 409, 'another account cannot confirm')
  const waiting = await qrPoll(t)
  assert.equal(waiting.data.state, 'SCANNED')
  assert.equal(waiting.data.scannedBy, 'v1***1')
  assert.equal(waiting.cookie, '', 'no session before confirmation')
  assert.equal((await qrConfirm(phone, t.code)).data.state, 'CONFIRMED')
  assert.equal((await qrConfirm(phone, t.code)).data.state, 'CONFIRMED', 'confirm is idempotent')
  // 20 desktops racing on the same confirmed ticket: exactly one session.
  const polls = await Promise.all(Array.from({ length: 20 }, () => qrPoll(t)))
  assert.deepEqual(counts(polls.map((p) => p.status)), { 200: 1, 410: 19 }, 'one redemption')
  const won = polls.find((p) => p.status === 200)
  assert.equal(won.data.state, 'CONFIRMED')
  assert.equal(won.data.grant.user.id, phone.id, 'session for the phone owner')
  assert.ok(won.cookie.startsWith('sh_refresh='), 'refresh cookie issued')
  assert.ok(polls.filter((p) => p.status === 410).every((p) => p.message === '二维码已使用，请刷新'))
  const me = await call(core, '/api/v1/me', { token: won.data.grant.accessToken })
  assert.equal(me.data.username, 'v14u500001')
  const rotated = await call(core, '/api/v1/auth/refresh', { method: 'POST', cookie: won.cookie })
  assert.equal(rotated.status, 200, 'the QR session refreshes like any other')
  const devices = (await call(core, '/api/v1/me/sessions', { token: phone.token })).data
  assert.ok(devices.some((d) => d.name === 'Windows · 星集桌面'), 'listed under 登录设备')
  ok('PENDING -> SCANNED (masked v1***1) -> CONFIRMED; 20 racing polls -> 1 session + 19 x 410; refresh works; listed as a device')

  // Used codes stay used.
  assert.equal((await qrPoll(t)).status, 410)
  assert.equal((await qrScan(phone, t.code)).status, 410)
  assert.equal((await qrConfirm(phone, t.code)).status, 410)
  ok('a used code cannot be polled, scanned or confirmed again (410)')

  // Decline.
  const d = await ticket()
  await qrScan(phone, d.code)
  assert.equal((await qrConfirm(phone, d.code, false)).data.state, 'REJECTED')
  assert.equal((await qrConfirm(phone, d.code, true)).status, 409, 'no change of mind after declining')
  const declined = await qrPoll(d)
  assert.equal(declined.data.state, 'REJECTED')
  assert.equal(declined.data.grant, null)
  assert.equal(declined.cookie, '')
  assert.equal((await qrScan(other, d.code)).status, 410, 'declined code is dead for everyone')
  ok('decline -> REJECTED, no session, cannot be confirmed or rescanned afterwards')

  // Expiry: an unscanned code, and a confirmed one that nobody polled in time.
  const e1 = await ticket()
  const e2 = await ticket()
  await qrScan(phone, e2.code)
  await qrConfirm(phone, e2.code)
  await sleep(TTL * 1000 + 600)
  assert.equal((await qrScan(phone, e1.code)).status, 410)
  assert.equal((await qrPoll(e1)).status, 410)
  const late = await qrPoll(e2)
  assert.equal(late.status, 410, 'confirmed but expired: never redeemed')
  assert.equal(late.message, '二维码已过期，请刷新')
  assert.equal(late.cookie, '')
  ok(`after ${TTL} s an unscanned code and a confirmed-but-unclaimed code both get 410 and no session`)

  // Ten phones scanning one code at once: one owner.
  const many = await Promise.all(Array.from({ length: 10 }, (_, i) => user(500100 + i, '微信小程序')))
  const c = await ticket()
  const scans = await Promise.all(many.map((s) => qrScan(s, c.code)))
  assert.deepEqual(counts(scans.map((r) => r.status)), { 200: 1, 409: 9 })
  ok('10 accounts scanning the same code at once: 1 x 200 + 9 x 409')

  // Redis keeps hashes only (the earlier tickets have expired by now; c and f are live).
  const f = await ticket('Redis check')
  const keys = redis('--scan', '--pattern', 'starhub:v2:qr:*').split(/\r?\n/).filter(Boolean)
  assert.ok(keys.length >= 2, 'tickets live in Redis')
  const dump = keys.map((k) => k + ' ' + redis('HGETALL', k)).join('\n')
  for (const v of [t.code, t.secret, d.code, d.secret, c.code, c.secret, f.code, f.secret]) assert.ok(!dump.includes(v), 'plain QR value in Redis')
  ok(`Redis holds ${keys.length} tickets under SHA-256 keys; no code or secret in plain text`)

  // Sign-in notices.
  const sec = (await notices(phone, '?kind=SECURITY')).data.items
  assert.ok(sec.some((n) => n.title === '扫码登录了新设备' && n.body.startsWith('Windows · 星集桌面') && n.link === 'devices'))
  ok('QR sign-in leaves a SECURITY notice on the account')
}

// ---- kick and catch-up -------------------------------------------------------------------------
class Sock {
  static async open(token, label) {
    const t = await call(im, '/api/v1/im/tickets', { token, method: 'POST' })
    assert.equal(t.status, 200, label + ' ticket ' + t.raw)
    const s = new Sock()
    s.label = label
    s.frames = []
    s.ws = new WebSocket('ws://127.0.0.1:8144' + t.data.path)
    await new Promise((resolve, reject) => { s.ws.onopen = resolve; s.ws.onerror = () => reject(Error(label + ' socket')) })
    s.ws.onmessage = (e) => s.frames.push(JSON.parse(String(e.data)))
    s.ws.onclose = (e) => { s.closed = { code: e.code } }
    s.ws.send(JSON.stringify({ t: 'auth', ticket: t.data.ticket }))
    await waitFor(() => s.frames.some((f) => f.t === 'ready'), label + ' ready')
    return s
  }
  close() { try { this.ws.close(1000) } catch {} }
}
async function waitFor(check, label, timeout = 10000) {
  const end = Date.now() + timeout
  while (Date.now() < end) {
    if (await check()) return
    await sleep(50)
  }
  throw Error('Timed out: ' + label)
}

async function kick() {
  console.log('== Device removal closes the chat socket; signing in again catches up')
  const seller = await student(3)
  const laptop = await user(500200, '电脑 · Edge')
  const desktop = await qrLogin(laptop)
  const conv = await call(im, '/api/v1/conversations', { token: desktop.token, body: { listingId: '102' } })
  assert.ok([200, 201].includes(conv.status), conv.raw)
  const c = conv.data.id
  const hello = await call(im, `/api/v1/conversations/${c}/messages`, { token: desktop.token,
    body: { clientMsgId: key().replaceAll('-', ''), type: 'TEXT', body: 'V14PRIVATE 你好，还在吗' } })
  assert.ok([200, 201].includes(hello.status), hello.raw)
  const seen = hello.data.message.seq
  const sd = await Sock.open(desktop.token, 'desktop')
  const sl = await Sock.open(laptop.token, 'laptop')

  // The laptop removes the desktop session.
  assert.equal((await call(core, '/api/v1/me/sessions/' + desktop.sid, { token: laptop.token, method: 'DELETE' })).status, 200)
  const started = Date.now()
  await waitFor(() => sd.closed, 'desktop socket closed', 12000)
  assert.equal(sd.closed.code, 4401)
  const closedIn = Date.now() - started
  assert.equal((await call(core, '/api/v1/me', { token: desktop.token })).status, 401, 'old access token dead')
  assert.equal((await call(core, '/api/v1/auth/refresh', { method: 'POST', cookie: desktop.cookie })).status, 401, 'refresh dead')
  assert.equal((await call(im, '/api/v1/im/tickets', { token: desktop.token, method: 'POST' })).status, 401, 'no new socket')
  assert.equal((await call(core, '/api/v1/me', { token: laptop.token })).status, 200, 'laptop untouched')
  assert.ok(!sl.closed, 'laptop socket stays open')
  ok(`removed device: socket closed with 4401 in ${closedIn} ms, token, refresh and tickets refused; the laptop stays online`)

  // Seller writes while the desktop is gone; the laptop still gets them live.
  const sent = []
  for (let i = 1; i <= 5; i++) {
    const r = await call(im, `/api/v1/conversations/${c}/messages`, { token: seller.token,
      body: { clientMsgId: key().replaceAll('-', ''), type: 'TEXT', body: `V14PRIVATE 离线消息 ${i}` } })
    assert.ok([200, 201].includes(r.status), r.raw)
    sent.push(r.data.message)
  }
  await waitFor(() => sent.every((m) => sl.frames.some((f) => f.t === 'msg' && f.m.id === m.id)), 'laptop live', 8000)

  // Sign in again by QR; a fresh socket plus one sync page brings back exactly what was missed.
  const again = await qrLogin(laptop)
  const s2 = await Sock.open(again.token, 'desktop-again')
  const page = await call(im, `/api/v1/conversations/${c}/messages?afterSeq=${seen}&limit=50`, { token: again.token })
  assert.equal(page.status, 200, page.raw)
  assert.deepEqual(page.data.items.map((m) => m.id), sent.map((m) => m.id), 'missed messages in order')
  assert.deepEqual(page.data.items.map((m) => m.seq), sent.map((_, i) => seen + 1 + i), 'no gap, no duplicate')
  const unread = await call(im, '/api/v1/im/unread', { token: again.token })
  assert.ok(unread.data.total >= 5, 'unread counts the missed messages')
  const live = await call(im, `/api/v1/conversations/${c}/messages`, { token: seller.token,
    body: { clientMsgId: key().replaceAll('-', ''), type: 'TEXT', body: 'V14PRIVATE 重新上线后' } })
  await waitFor(() => s2.frames.some((f) => f.t === 'msg' && f.m.id === live.data.message.id), 'new socket live', 8000)
  ok('5 messages sent while removed come back in order after a QR sign-in (seq contiguous), and pushes resume')
  for (const s of [sl, s2]) s.close()
}

// ---- notification center -----------------------------------------------------------------------
async function notice() {
  console.log('== Notification center: orders, errands, community, security; unread, paging, read, isolation')
  const unauth = await call(core, '/api/v1/me/notifications')
  assert.equal(unauth.status, 401)

  // Security: every password sign-in.
  const a = await user(500300, '电脑 · Chrome')
  const sec = (await notices(a, '?kind=SECURITY')).data.items
  assert.ok(sec.some((n) => n.title === '账号在新设备登录' && n.body.startsWith('电脑 · Chrome')))

  // Orders: the seller hears about the reservation, the other party about a cancellation, once each.
  const seller = await student(3)
  const buyer = await user(500301)
  const listing = await call(core, '/api/v1/listings/103', { token: buyer.token })
  const k = key()
  const body = { listingId: '103', expectedVersion: listing.data.version }
  const order = await call(core, '/api/v1/orders', { token: buyer.token, body, headers: { 'Idempotency-Key': k } })
  assert.equal(order.status, 201, order.raw)
  assert.equal((await call(core, '/api/v1/orders', { token: buyer.token, body, headers: { 'Idempotency-Key': k } })).status, 201, 'replay')
  const link = 'order:seller:' + order.data.id
  const sellerOrder = async () => (await notices(seller, '?kind=ORDER&limit=50')).data.items.filter((n) => n.link === link)
  assert.deepEqual((await sellerOrder()).map((n) => n.title), ['商品被预约'], 'one notice despite the replay')
  const cancel = await call(core, `/api/v1/orders/${order.data.id}/cancel`, { token: buyer.token, body: {}, headers: { 'Idempotency-Key': key() } })
  assert.equal(cancel.status, 200, cancel.raw)
  assert.deepEqual((await sellerOrder()).map((n) => n.title), ['预约已取消', '商品被预约'])
  const buyerOrder = (await notices(buyer, '?kind=ORDER')).data.items.filter((n) => n.link.endsWith(':' + order.data.id))
  assert.equal(buyerOrder.length, 0, 'the buyer did both actions: nothing to tell them')
  ok('orders: reservation (replayed) -> 1 notice for the seller; buyer cancels -> seller told, buyer not')

  // Errands: same transaction as the legacy errand notice.
  const requester = await user(500302)
  const errand = await call(core, '/api/v1/errands', { token: requester.token, headers: { 'Idempotency-Key': key() },
    body: { title: '帮取 V14 快递', pickup: '菜鸟驿站', dropoff: '北区 6 号楼', note: '到了打电话', rewardCent: 500 } })
  assert.equal(errand.status, 201, errand.raw)
  const grab = await call(core, `/api/v1/errands/${errand.data.id}/grab`, { token: seller.token, body: { epoch: 0 }, headers: { 'Idempotency-Key': key() } })
  assert.equal(grab.status, 200, grab.raw)
  const en = (await notices(requester, '?kind=ERRAND')).data.items
  assert.equal(en.length, 1)
  assert.equal(en[0].title, '跑腿「帮取 V14 快递」')
  assert.equal(en[0].body, '跑腿员已接单，请留意取件进度')
  assert.equal(en[0].link, 'errand:' + errand.data.id)
  const legacy = (await call(core, '/api/v1/me/errand-notices', { token: requester.token })).data.items
  assert.ok(legacy.some((n) => n.errandId === errand.data.id && n.state === 'ACCEPTED'), 'legacy list unchanged')
  ok('errands: grab -> requester notice (and the V0.11 errand notice) in one transaction')

  // Community: comments by others, replays, own comments, moderation, failed actions.
  const author = await user(500303)
  const commenter = await user(500304)
  const post = await call(core, '/api/v1/posts', { token: author.token, headers: { 'Idempotency-Key': key() },
    body: { kind: 'POST', title: 'V14 二手教材交换', body: '有高数和线代，想换大物。' } })
  assert.equal(post.status, 201, post.raw)
  const ck = key()
  const comment = (s, text, kk = key()) => call(core, `/api/v1/posts/${post.data.id}/comments`, { token: s.token, body: { body: text }, headers: { 'Idempotency-Key': kk } })
  assert.equal((await comment(commenter, '我有大物，私聊', ck)).status, 200)
  assert.equal((await comment(commenter, '我有大物，私聊', ck)).status, 200, 'replay')
  assert.equal((await comment(author, '好的谢谢')).status, 200, 'own comment')
  const internal = (action, reason) => call(core, `/internal/admin/posts/${post.data.id}/moderate`, {
    body: { action, reason }, headers: { 'X-Internal-Key': env.STARHUB_INTERNAL_KEY, 'X-Operator-Id': '1' } })
  assert.equal((await internal('HIDE', '含联系方式，请修改后再发')).status, 200)
  assert.equal((await comment(commenter, '还在吗')).status, 404, 'hidden post is gone for others')
  assert.equal((await internal('RESTORE', '已核实')).status, 200)
  const cn = (await notices(author, '?kind=COMMUNITY')).data.items
  assert.deepEqual(cn.map((n) => n.title), ['帖子已恢复显示', '帖子已被平台隐藏', '「V14 二手教材交换」有新评论'])
  assert.equal(cn[2].body, '我有大物，私聊')
  assert.equal(cn[1].body, '「V14 二手教材交换」：含联系方式，请修改后再发')
  assert.ok(cn.every((n) => n.link === 'post:' + post.data.id))
  assert.equal(Number(sql(`SELECT COUNT(*) FROM user_notice WHERE user_id=${author.id} AND kind='COMMUNITY'`)), 3, 'DB agrees')
  ok('community: comment (replayed once) -> 1 notice, own comment none, hide/restore notices, refused comment leaves none')

  // Unread counts, paging, reading.
  let u = (await call(core, '/api/v1/me/notifications/unread', { token: author.token })).data
  assert.equal(u.byKind.COMMUNITY, 3)
  assert.equal(u.byKind.SECURITY, 1)
  assert.equal(u.total, 4)
  const seenIds = []
  let before = ''
  for (let pages = 0; pages < 5; pages++) {
    const p = await notices(author, '?limit=1' + (before ? '&before=' + before : ''))
    seenIds.push(...p.data.items.map((n) => n.id))
    if (!p.data.nextBefore) break
    before = p.data.nextBefore
  }
  assert.equal(seenIds.length, 4)
  assert.equal(new Set(seenIds).size, 4, 'no duplicates')
  assert.deepEqual([...seenIds].sort((x, y) => Number(y) - Number(x)), seenIds, 'newest first')
  // Another account cannot read or mark these.
  assert.ok(!(await notices(commenter, '?limit=50')).data.items.some((n) => seenIds.includes(n.id)), 'isolation')
  await call(core, '/api/v1/me/notifications/read', { token: commenter.token, body: { id: seenIds[0] } })
  await call(core, '/api/v1/me/notifications/read', { token: commenter.token, body: { upTo: seenIds[0] } })
  assert.equal((await call(core, '/api/v1/me/notifications/unread', { token: author.token })).data.total, 4, 'still unread')
  u = (await call(core, '/api/v1/me/notifications/read', { token: author.token, body: { id: cn[2].id } })).data
  assert.equal(u.total, 3)
  u = (await call(core, '/api/v1/me/notifications/read', { token: author.token, body: { upTo: seenIds[0], kind: 'COMMUNITY' } })).data
  assert.deepEqual([u.total, u.byKind.COMMUNITY, u.byKind.SECURITY], [1, 0, 1])
  u = (await call(core, '/api/v1/me/notifications/read', { token: author.token, body: { upTo: seenIds[0] } })).data
  assert.equal(u.total, 0)
  assert.ok((await notices(author)).data.items.every((n) => n.read))
  for (const q of ['?kind=FOO', '?limit=0', '?limit=51', '?before=abc'])
    assert.equal((await notices(author, q)).status, 400, q)
  for (const b of [{}, { upTo: 'x' }, { upTo: '1', kind: 'FOO' }, { id: '-1' }])
    assert.equal((await call(core, '/api/v1/me/notifications/read', { token: author.token, body: b })).status, 400, JSON.stringify(b))
  ok('unread by kind, paging 1 at a time (4 rows, newest first, no duplicates), read one / by kind / all, other account no effect, 400s')
}

async function limits() {
  console.log('== Gateway limits on QR tickets and polls')
  const starts = await Promise.all(Array.from({ length: 14 }, () => qrStart(undefined, gw)))
  const sc = counts(starts.map((r) => r.status))
  assert.ok(sc[429] >= 3 && sc[200] >= 1, JSON.stringify(sc))
  for (const r of starts) if (r.status === 200) remember(r.data.code, r.data.secret)
  const t = starts.find((r) => r.status === 200).data
  const polls = []
  for (let i = 0; i < 60; i++) polls.push(qrPoll(t, gw))
  const pc = counts((await Promise.all(polls)).map((r) => r.status))
  assert.ok(pc[429] >= 10 && pc[200] >= 30, JSON.stringify(pc))
  ok(`14 tickets from one address: ${JSON.stringify(sc)}; 60 polls: ${JSON.stringify(pc)}`)
}

async function logs() {
  console.log('== Log scan: no tokens, QR codes, secrets or chat text in service logs')
  const values = readFileSync('.local/v14-values.txt', 'utf8').split(/\r?\n/).filter(Boolean)
  assert.ok(values.length >= 20)
  const files = ['core', 'gateway', 'im'].flatMap((n) => [`.local/v14-${n}.log`, `.local/v14-${n}.err`]).filter(existsSync)
  for (const f of files) {
    const text = readFileSync(f, 'utf8')
    assert.ok(!text.includes('Bearer '), f + ' has a bearer token')
    assert.ok(!text.includes('V14PRIVATE'), f + ' has chat text')
    assert.ok(!text.includes('sh_refresh='), f + ' has a refresh cookie')
    for (const v of values) assert.ok(!text.includes(v), f + ' has a QR value')
  }
  ok(`${files.length} log files, ${values.length} QR values: none found`)
}

const modes = { qr, kick, notices: notice, limits, logs }
const mode = process.argv[2]
if (!modes[mode]) throw Error('mode: ' + Object.keys(modes).join(', '))
await modes[mode]()
