// Online demo (GitHub Pages): an in-browser stand-in for the StarHub API, only in builds made with
// VITE_DEMO=1. It answers /api/v1/... with the same envelope {code,message,data,requestId} as the real
// gateway, keeps its state in localStorage, and covers the student web app: sign-in (password and a
// simulated QR scan), market search and detail, reservations and the order flow, coupons, chat (no live
// push: the demo has no WebSocket server) and the notification center. Publishing and the merchant
// workbench need the real backend. Nothing leaves the browser.
type Json = Record<string, unknown>
type User = { id: string; username: string; campusId: number; campusName: string }
type Listing = { id: string; categoryId: string; title: string; description: string; priceCent: number; sellerId: string; status: string; version: number; publishedAt: string }

const KEY = 'starhub-demo-v1'
const PASSWORD = 'starhub'
const USERS: Record<string, User> = {
  student1: { id: '1', username: 'student1', campusId: 1, campusName: '湖畔校区' },
  student3: { id: '3', username: 'student3', campusId: 1, campusName: '湖畔校区' },
}
const CATEGORIES = [{ id: '1', name: '数码' }, { id: '2', name: '书籍' }, { id: '3', name: '生活' }, { id: '4', name: '运动' }]
const seed = (): Json => ({
  session: null as string | null,
  devices: [] as Json[],
  listings: ([
    ['101', '1', '银色头戴式降噪耳机', '耳罩刚换新，附充电线和收纳包。图书馆南门可试戴。', 28900, '2026-12-11T14:00:00'],
    ['102', '1', '复古旁轴胶片相机', '35mm 胶卷，测光正常，镜头通透。周三下午可在艺术楼面交。', 46000, '2026-12-11T13:00:00'],
    ['103', '2', '设计与色彩入门三册', '含色彩构成、视觉设计和版式基础，少量铅笔笔记。三本一起出。', 3950, '2026-12-11T12:00:00'],
    ['104', '3', '奶油黄阅读台灯', '三档调光，灯杆可调角度，适合宿舍书桌。可在二食堂门口取。', 4500, '2026-12-11T11:00:00'],
    ['105', '4', '室内外两用篮球', '标准七号球，打过几场，气密性好。晚课后体育馆见。', 6500, '2026-12-10T15:00:00'],
    ['106', '3', '松绿色随行保温杯', '容量 500 毫升，带提手，未拆封。北区宿舍自取。', 3200, '2026-12-10T14:00:00'],
    ['107', '1', '白色无线机械键盘', '紧凑布局，茶轴，带接收器和原包装，支持现场试打。', 12800, '2026-12-10T13:00:00'],
    ['108', '4', '轻量通勤双肩包', '能装下 14 英寸电脑，两侧有水壶袋，背带完好。', 7800, '2026-12-10T12:00:00'],
  ] as const).map(([id, categoryId, title, description, priceCent, publishedAt]) => ({
    id, categoryId, title, description, priceCent, sellerId: '3', status: 'ON_SALE', version: 1, publishedAt,
  })),
  orders: [] as Json[],
  notices: [] as Json[],
  campaigns: [{ id: '9001', title: '湖畔咖啡 · 拿铁买一送一', description: '演示活动：每人限领一张，到店出示券码核销。', shopName: '湖畔咖啡',
    timezone: 'Asia/Shanghai', total: 100, remaining: 37 }],
  claims: [] as Json[],
  vouchers: [] as Json[],
  conversations: [] as Json[],
  messages: [] as Json[],
  seq: 1000,
})
let db: Json
function load() {
  try { db = JSON.parse(localStorage.getItem(KEY) ?? '') } catch { db = seed() }
  if (!db || !db.listings) db = seed()
}
const save = () => localStorage.setItem(KEY, JSON.stringify(db))
const next = () => String((db.seq as number)++ + 1)
const now = () => new Date().toISOString()
const list = <T = Json>(k: string) => db[k] as T[]
const me = (): User | undefined => (db.session ? USERS[db.session as string] : undefined)
const listing = (id: string) => list<Listing>('listings').find((l) => l.id === id)
const category = (id: string) => CATEGORIES.find((c) => c.id === id)?.name ?? ''
const item = (l: Listing) => ({ id: l.id, version: l.version, sellerId: l.sellerId, images: [], title: l.title, priceCent: l.priceCent,
  categoryName: category(l.categoryId), description: l.description, highlight: null })

class Reply { constructor(public status: number, public data: unknown, public message = 'OK') {} }
const ok = (data: unknown, status = 200) => new Reply(status, data)
const fail = (status: number, message: string) => new Reply(status, null, message)

function notify(user: string, kind: string, title: string, body: string, link: string) {
  list('notices').unshift({ id: next(), user, kind, title, body, link, read: false, createdAt: now() })
}
function unread(user: string) {
  const mine = list('notices').filter((n) => n.user === user && !n.read)
  const byKind: Record<string, number> = { ORDER: 0, ERRAND: 0, COMMUNITY: 0, SECURITY: 0 }
  for (const n of mine) byKind[n.kind as string]++
  return { total: mine.length, byKind }
}
function grant(username: string, device: string) {
  db.session = username
  const u = USERS[username]
  list('devices').forEach((d) => (d.current = false))
  const method = device.includes('扫码') ? 'QR' : 'PASSWORD'
  list('devices').push({ sid: next(), name: device, loginTime: Date.now(), current: true, method, network: '本机' })
  logins().unshift({ id: next(), user: u.id, method, device, network: '本机', success: true, reason: '', risk: 'NEW_DEVICE', at: now() })
  notify(u.id, 'SECURITY', method === 'QR' ? '扫码登录了新设备' : '账号在新设备登录', device + ' 已登录。如果不是你本人，请在“账号与安全”里移除它。', 'security')
  return { user: u, accessToken: 'demo-' + username }
}
// V0.24 account center. Older saved demo states lack these keys, so they are created on first use.
const logins = () => ((db.logins ??= []) as Json[])
const profiles = () => ((db.profiles ??= {}) as Record<string, Json>)
const blocks = () => ((db.blocks ??= []) as Json[])
function profileOf(id: string) {
  return (profiles()[id] ??= { nickname: id === '3' ? '湖畔小卖部' : '', bio: id === '3' ? '常驻湖畔校区，耳机相机都能面交试用。' : '', gender: 'UNKNOWN', avatar: null,
    privacy: { profileVisibility: 'CAMPUS', showListings: true, showGender: false, loginAlertEmail: true } })
}
function accountOf(u: User) {
  const p = profileOf(u.id)
  return { id: u.id, username: u.username, usernameEditable: false, campusId: u.campusId, campusName: u.campusName, nickname: p.nickname, bio: p.bio,
    gender: p.gender, avatar: p.avatar, passwordSet: true, wechat: { configured: false, bound: false, boundAt: null }, email: null,
    privacy: p.privacy, deleteAfter: null, mailConfigured: false }
}
const nameOf = (id: string) => { const u = Object.values(USERS).find((x) => x.id === id)!; return (profileOf(id).nickname as string) || u.username }
function order(o: Json) {
  const l = listing(o.listingId as string)!
  return { ...o, title: l.title, description: l.description, priceCent: l.priceCent, images: [] }
}
function campaign(c: Json, user: string) {
  const start = new Date(Date.now() - 3600e3).toISOString(), end = new Date(Date.now() + 7 * 86400e3).toISOString()
  const mine = list('claims').find((x) => x.campaignId === c.id && x.user === user)
  return { ...c, startAt: start, endAt: end, voucherExpiresAt: new Date(Date.now() + 30 * 86400e3).toISOString(),
    remainingSource: 'redis', phase: (c.remaining as number) > 0 ? 'LIVE' : 'SOLD_OUT', paused: false, mine: mine ? claimView(mine) : null }
}
function claimView(c: Json) {
  // The real pipeline issues the voucher asynchronously (Redis -> RabbitMQ -> worker); mimic the delay.
  const done = Date.now() - Number(c.at) > 1500
  const v = list('vouchers').find((x) => x.requestId === c.requestId)
  return { requestId: c.requestId, campaignId: c.campaignId, state: done ? 'SUCCEEDED' : 'PROCESSING', reason: null,
    acceptedAt: new Date(Number(c.at)).toISOString(), voucher: done ? v ?? null : null }
}
function conversation(c: Json, user: string) {
  const l = listing(c.listingId as string)!
  const msgs = list('messages').filter((m) => m.conversationId === c.id)
  const last = msgs[msgs.length - 1]
  const buyer = c.buyerId === user
  return { id: c.id, role: buyer ? 'BUYER' : 'SELLER', listing: { id: l.id, title: l.title, priceCent: l.priceCent, image: null, status: l.status, available: true },
    peer: buyer ? { id: '3', name: 'student3' } : { id: '1', name: 'student1' }, lastSeq: last ? last.seq : 0, readSeq: last ? last.seq : 0,
    peerReadSeq: last ? last.seq : 0, unread: 0, lastMessage: last ? { seq: last.seq, type: 'TEXT', preview: last.text, senderId: last.senderId, createdAt: last.createdAt } : null,
    updatedAt: last ? last.createdAt : c.createdAt, canSend: true, notice: '演示版没有实时推送，对方的回复刷新页面后可见', created: false }
}

const qr: Record<string, number> = {}
async function route(method: string, url: URL, body: Json): Promise<Reply> {
  const p = url.pathname.replace(/^.*?\/api\/v1/, '')
  const q = url.searchParams
  // --- auth
  if (p === '/auth/login' && method === 'POST') {
    const u = USERS[String(body.username)]
    if (!u || body.password !== PASSWORD || Number(body.campusId) !== u.campusId) return fail(401, '校区、账号或密码不正确')
    return ok(grant(u.username, String(body.device ?? '电脑')))
  }
  if (p === '/auth/refresh') return db.session ? ok({ user: me(), accessToken: 'demo-' + db.session }) : fail(401, '未登录')
  if (p === '/auth/logout') { db.session = null; return ok(null) }
  if (p === '/auth/password/forgot') return ok(null)
  if (p === '/auth/password/reset') return fail(400, '验证码不正确或已过期')
  if (p === '/auth/qr' && method === 'POST') {
    const code = crypto.randomUUID().replaceAll('-', '')
    qr[code] = Date.now()
    return ok({ code, secret: code + code, expiresIn: 120, expiresAt: new Date(Date.now() + 120e3).toISOString() })
  }
  if (p === '/auth/qr/poll') {
    const t = qr[String(body.code)]
    if (!t) return fail(410, '二维码已使用，请刷新')
    const age = Date.now() - t
    // Demo only: a phone "scans" after 3 s and confirms after 6 s.
    if (age < 3000) return ok({ state: 'PENDING', scannedBy: null, grant: null })
    if (age < 6000) return ok({ state: 'SCANNED', scannedBy: 'st***1', grant: null })
    delete qr[String(body.code)]
    return ok({ state: 'CONFIRMED', scannedBy: 'st***1', grant: grant('student1', '电脑 · 浏览器 · 扫码') })
  }
  const user = me()
  if (!user) return fail(401, '请先登录')
  const u = user.id
  // --- devices
  if (p === '/me/sessions') return ok(db.devices)
  if (p.startsWith('/me/sessions/') && method === 'DELETE') {
    db.devices = list('devices').filter((d) => d.sid !== p.split('/')[3])
    return ok(null)
  }
  if (p === '/me/sessions/revoke-others') {
    const ended = list('devices').filter((d) => !d.current).length
    db.devices = list('devices').filter((d) => d.current)
    return ok({ ended })
  }
  // --- V0.24 account center
  if (p === '/me/account') return ok(accountOf(user))
  if (p === '/me/profile' && method === 'PUT') {
    const nickname = String(body.nickname ?? '').trim(), bio = String(body.bio ?? '').trim()
    if ([...nickname].length > 20 || [...bio].length > 120) return fail(400, '昵称最多 20 字，简介最多 120 字')
    Object.assign(profileOf(u), { nickname, bio, gender: body.gender ?? 'UNKNOWN', avatar: null })
    return ok(accountOf(user))
  }
  if (p === '/me/privacy' && method === 'PUT') {
    profileOf(u).privacy = { ...(profileOf(u).privacy as Json), ...body }
    return ok(accountOf(user))
  }
  if (p === '/me/logins') return ok({ items: logins().filter((e) => e.user === u), nextBefore: null })
  if (p === '/me/deletion' && method === 'GET') return ok({ blockers: ['在线体验版不支持注销账号'] })
  if (p === '/me/blocks') return ok(blocks().filter((b) => b.user === u).map((b) => ({ userId: b.blocked, name: nameOf(b.blocked as string), avatar: null, blockedAt: b.at })))
  if (/^\/me\/blocks\/\d+$/.test(p)) {
    const other = p.split('/')[3]
    if (other === u) return fail(400, '不能拉黑自己')
    db.blocks = blocks().filter((b) => !(b.user === u && b.blocked === other))
    if (method === 'PUT') blocks().push({ user: u, blocked: other, at: now() })
    return ok(blocks().filter((b) => b.user === u).map((b) => ({ userId: b.blocked, name: nameOf(b.blocked as string), avatar: null, blockedAt: b.at })))
  }
  if (/^\/users\/\d+$/.test(p)) {
    const id = p.split('/')[2], owner = Object.values(USERS).find((x) => x.id === id)
    if (!owner || blocks().some((b) => b.user === id && b.blocked === u)) return fail(404, '主页不存在')
    const pr = profileOf(id), privacy = pr.privacy as Json, self = id === u
    const limited = !self && privacy.profileVisibility === 'PRIVATE'
    return ok({ id, username: owner.username, nickname: pr.nickname, bio: limited ? '' : pr.bio, gender: self || privacy.showGender ? pr.gender : 'UNKNOWN',
      avatar: pr.avatar, campusName: owner.campusName, self, blockedByMe: blocks().some((b) => b.user === u && b.blocked === id), limited,
      listings: limited || !privacy.showListings ? [] : list<Listing>('listings').filter((l) => l.sellerId === id && l.status === 'ON_SALE')
        .map((l) => ({ id: l.id, title: l.title, priceCent: l.priceCent, image: null })) })
  }
  if (p.startsWith('/me/password') || p.startsWith('/me/email') || p.startsWith('/me/wechat') || p.startsWith('/me/deletion'))
    return fail(400, '在线体验版不支持这项操作，请在本地版体验')
  // --- market
  if (p === '/categories') return ok(CATEGORIES)
  if (p === '/search/release') return ok(null)
  if (p === '/search/suggest') {
    const k = (q.get('q') ?? '').trim()
    return ok({ items: k ? list<Listing>('listings').filter((l) => l.status === 'ON_SALE' && l.title.includes(k)).slice(0, 6).map((l) => ({ id: l.id, title: l.title })) : [] })
  }
  if (p === '/search/listings') {
    const k = (q.get('q') ?? '').trim(), cat = q.get('categoryId'), min = q.get('minPriceCent'), max = q.get('maxPriceCent')
    let rows = list<Listing>('listings').filter((l) => l.status === 'ON_SALE' && (!k || (l.title + l.description).includes(k)) &&
      (!cat || l.categoryId === cat) && (!min || l.priceCent >= Number(min)) && (!max || l.priceCent <= Number(max)))
    const sort = q.get('sort') ?? 'latest'
    rows = [...rows].sort((a, b) => sort === 'price_asc' ? a.priceCent - b.priceCent : sort === 'price_desc' ? b.priceCent - a.priceCent : b.publishedAt.localeCompare(a.publishedAt))
    return ok({ items: rows.map(item), degraded: false, nextCursor: null, reset: false, sort, total: rows.length })
  }
  if (/^\/listings\/\d+$/.test(p) && method === 'GET') {
    const l = listing(p.split('/')[2])
    return l && (l.status === 'ON_SALE' || l.status === 'RESERVED') ? ok(item(l)) : fail(404, '商品不存在')
  }
  if (p === '/me/listings') return ok([])
  if (p === '/merchant/me') return ok({ shops: [] })
  // --- orders
  if (p === '/orders' && method === 'POST') {
    const l = listing(String(body.listingId))
    if (!l) return fail(404, '商品不存在')
    if (l.sellerId === u) return fail(409, '不能预约自己的商品')
    if (l.status !== 'ON_SALE' || l.version !== Number(body.expectedVersion)) return fail(409, '商品已被预约')
    l.status = 'RESERVED'; l.version++
    const o = { id: next(), listingId: l.id, buyerId: u, sellerId: l.sellerId, createdAt: now(), expiresAt: new Date(Date.now() + 24 * 3600e3).toISOString(), state: 'RESERVED' }
    list('orders').unshift(o)
    notify(l.sellerId, 'ORDER', '商品被预约', `「${l.title}」被预约了，请在 24 小时内完成面交。`, 'order:seller:' + o.id)
    return ok(order(o), 201)
  }
  if (p === '/me/orders') {
    const side = q.get('side') === 'seller' ? 'sellerId' : 'buyerId'
    return ok(list('orders').filter((o) => o[side] === u).map(order))
  }
  if (p === '/me/notices') return ok([])
  const om = p.match(/^\/orders\/(\d+)(?:\/(cancel|handover|confirm))?$/)
  if (om) {
    const o = list('orders').find((x) => x.id === om[1] && (x.buyerId === u || x.sellerId === u))
    if (!o) return fail(404, '订单不存在')
    if (!om[2]) return ok(order(o))
    const l = listing(o.listingId as string)!
    const to = { cancel: 'CANCELLED', handover: 'HANDED_OVER', confirm: 'COMPLETED' }[om[2]]!
    const allowed = (om[2] === 'cancel' && o.state === 'RESERVED') || (om[2] === 'handover' && o.state === 'RESERVED' && o.sellerId === u) ||
      (om[2] === 'confirm' && o.state === 'HANDED_OVER' && o.buyerId === u)
    if (!allowed) return fail(409, '订单状态已变化')
    o.state = to
    if (to === 'CANCELLED') { l.status = 'ON_SALE'; l.version++ }
    if (to === 'COMPLETED') l.status = 'SOLD'
    return ok(order(o))
  }
  // --- notifications
  if (p === '/me/notifications/unread') return ok(unread(u))
  if (p === '/me/notifications/read') {
    const all = !body.kind || body.kind === 'ALL'
    for (const n of list('notices'))
      if (n.user === u && (body.id ? n.id === body.id : (all || n.kind === body.kind) && (!body.upTo || Number(n.id) <= Number(body.upTo)))) n.read = true
    return ok(unread(u))
  }
  if (p === '/me/notifications') {
    const kind = q.get('kind') === 'ALL' ? null : q.get('kind')
    const items = list('notices').filter((n) => n.user === u && (!kind || n.kind === kind)).map(({ user: _u, ...n }) => n)
    return ok({ unread: unread(u), items, nextBefore: null })
  }
  // --- coupons
  if (p === '/marketing/campaigns') return ok({ items: list('campaigns').map((c) => campaign(c, u)), serverTime: now(), notice: '' })
  const cm = p.match(/^\/marketing\/campaigns\/(\d+)(\/claims)?$/)
  if (cm) {
    const c = list('campaigns').find((x) => x.id === cm[1])
    if (!c) return fail(404, '活动不存在')
    if (!cm[2]) return ok({ campaign: campaign(c, u), serverTime: now() })
    const had = list('claims').find((x) => x.campaignId === c.id && x.user === u)
    if (had) return new Reply(409, claimView(had), '你已领取过该活动')
    const claim = { requestId: 'c' + c.id + '-' + next(), campaignId: c.id, user: u, at: Date.now() }
    list('claims').push(claim)
    c.remaining = (c.remaining as number) - 1
    list('vouchers').unshift({ id: next(), requestId: claim.requestId, user: u, campaignId: c.id, title: c.title, shopId: '1', shopName: c.shopName,
      timezone: 'Asia/Shanghai', code: 'LH••••••••Q7', status: 'AVAILABLE', state: 'ISSUED', expiresAt: new Date(Date.now() + 30 * 86400e3).toISOString(), createdAt: now(), redeemedAt: null })
    return ok(claimView(claim), 202)
  }
  if (p.startsWith('/marketing/claims/')) {
    const c = list('claims').find((x) => x.requestId === p.split('/')[3] && x.user === u)
    return c ? ok(claimView(c)) : fail(404, '领取记录不存在')
  }
  if (p === '/marketing/me/vouchers') return ok(list('vouchers').filter((v) => v.user === u && claimView(list('claims').find((c) => c.requestId === v.requestId)!).state === 'SUCCEEDED'))
  if (/^\/marketing\/me\/vouchers\/\d+\/code$/.test(p)) {
    const v = list('vouchers').find((x) => x.id === p.split('/')[4] && x.user === u)
    return v ? ok({ id: v.id, code: 'LH7K2M9XQ7', shopName: v.shopName, timezone: v.timezone, expiresAt: v.expiresAt }) : fail(404, '券不存在')
  }
  // --- chat (REST only)
  if (p === '/im/tickets') return fail(503, '演示版没有实时连接')
  if (p === '/im/unread') return ok({ total: 0 })
  if (p === '/conversations' && method === 'POST') {
    const l = listing(String(body.listingId))
    if (!l) return fail(404, '商品不存在')
    if (l.sellerId === u) return fail(409, '不能和自己聊天')
    let c = list('conversations').find((x) => x.listingId === l.id && x.buyerId === u)
    if (!c) {
      c = { id: next(), listingId: l.id, buyerId: u, createdAt: now() }
      list('conversations').unshift(c)
      list('messages').push({ id: next(), conversationId: c.id, seq: 1, senderId: '3', clientMsgId: 'demo-' + c.id, type: 'TEXT',
        text: `你好，「${l.title}」还在，什么时候方便面交？`, card: null, createdAt: now() })
    }
    return ok({ ...conversation(c, u), created: true })
  }
  if (p === '/conversations') return ok(list('conversations').filter((c) => c.buyerId === u).map((c) => conversation(c, u)))
  const vm = p.match(/^\/conversations\/(\d+)(\/messages|\/read)?$/)
  if (vm) {
    const c = list('conversations').find((x) => x.id === vm[1] && x.buyerId === u)
    if (!c) return fail(404, '会话不存在')
    const msgs = list('messages').filter((m) => m.conversationId === c.id)
    const last = msgs.length ? (msgs[msgs.length - 1].seq as number) : 0
    if (!vm[2]) return ok(conversation(c, u))
    if (vm[2] === '/read') return ok({ readSeq: last, unread: 0 })
    if (method === 'POST') {
      const dup = msgs.find((m) => m.clientMsgId === body.clientMsgId)
      if (dup) return ok({ message: dup, replayed: true })
      const m = { id: next(), conversationId: c.id, seq: last + 1, senderId: u, clientMsgId: body.clientMsgId, type: 'TEXT', text: String(body.body ?? ''), card: null, createdAt: now() }
      list('messages').push(m)
      // The "seller" answers once; visible after a refresh (no live push in the demo).
      list('messages').push({ ...m, id: next(), seq: last + 2, senderId: '3', clientMsgId: 'demo-' + m.id, text: '好的，那就晚上七点图书馆南门见～' })
      return ok({ message: m, replayed: false }, 201)
    }
    const after = q.get('afterSeq'), before = q.get('beforeSeq'), limit = Number(q.get('limit') ?? 30)
    let rows = msgs.filter((m) => (!after || (m.seq as number) > Number(after)) && (!before || (m.seq as number) < Number(before)))
    rows = after ? rows.slice(0, limit) : rows.slice(-limit)
    return ok({ items: rows, lastSeq: last, readSeq: last, peerReadSeq: last, hasMore: false })
  }
  if (method !== 'GET') return fail(503, '演示版不支持这个操作，请在本地运行完整版本')
  return fail(404, '接口不存在')
}

export function installDemo() {
  load()
  const real = window.fetch.bind(window)
  window.fetch = async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = new URL(typeof input === 'string' ? input : input instanceof URL ? input.href : input.url, location.href)
    if (!url.pathname.includes('/api/v1/')) return real(input, init)
    let body: Json = {}
    try { body = typeof init?.body === 'string' ? JSON.parse(init.body) : {} } catch {}
    await new Promise((r) => setTimeout(r, 120))
    load()
    const r = await route((init?.method ?? 'GET').toUpperCase(), url, body)
    save()
    return new Response(JSON.stringify({ code: r.status, message: r.message, data: r.data, requestId: crypto.randomUUID() }),
      { status: r.status, headers: { 'Content-Type': 'application/json' } })
  }
}

export function resetDemo() {
  localStorage.removeItem(KEY)
  location.reload()
}
