// Deterministic V0.6 search fixture. Same seed and count always produce the same SQL.
// node tests/v06/fixture.mjs --seed 20261213 --count 10000 --out .local/x.sql
import { writeFileSync } from 'node:fs'
import { FIRST_ID, SPECIAL } from './ids.mjs'

const arg = (name, fallback) => {
  const i = process.argv.indexOf('--' + name)
  return i > 0 ? process.argv[i + 1] : fallback
}
const seed = Number(arg('seed', 20261213))
const count = Number(arg('count', 10000))
const out = arg('out', '')
if (!Number.isInteger(seed) || !Number.isInteger(count) || count < 100) throw Error('Invalid seed or count')

// mulberry32
let state = seed >>> 0
const random = () => {
  state = (state + 0x6d2b79f5) >>> 0
  let t = state
  t = Math.imul(t ^ (t >>> 15), t | 1)
  t ^= t + Math.imul(t ^ (t >>> 7), t | 61)
  return ((t ^ (t >>> 14)) >>> 0) / 4294967296
}
const pick = (items) => items[Math.floor(random() * items.length)]
const weighted = (pairs) => {
  let r = random() * pairs.reduce((s, [, w]) => s + w, 0)
  for (const [value, w] of pairs) if ((r -= w) < 0) return value
  return pairs.at(-1)[0]
}

const base = Date.UTC(2026, 11, 1, 0, 0, 0)
const slot = () => new Date(base - Math.floor(random() * 1500) * 60000)
const stamp = (d) => d.toISOString().slice(0, 19).replace('T', ' ')
const prices = Array.from({ length: 250 }, (_, i) => 100 + i * 397)
const goods = [
  ['降噪耳机', 1], ['蓝牙耳机', 1], ['RTX 3060 显卡', 1], ['机械键盘', 1], ['平板电脑', 1],
  ['考研资料', 2], ['高数教材', 2], ['C++ Primer', 2], ['英语四级真题', 2],
  ['宿舍台灯', 3], ['电饭煲', 3], ['收纳箱', 3], ['保温杯', 3],
  ['篮球', 4], ['羽毛球拍', 4], ['自行车', 4], ['瑜伽垫', 4],
]
const modifiers = ['九成新', '几乎全新', '宿舍自提', '图书馆面交', '100% 正品', '50*50 规格', 'a_b 型号', '[限时]', '可小刀', '']
const places = ['图书馆南门', '二食堂门口', '北区宿舍', '体育馆', '计算机楼', '艺术楼']
const extras = ['附赠降噪耳机收纳包', '送原装充电线', '支持现场试用', '有少量使用痕迹', '箱说齐全', '']

const sellers = []
for (let id = 2001; id <= 2030; id++) sellers.push([id, id <= 2012 ? 1 : id <= 2024 ? 2 : 3])
const sellersOf = (campus) => sellers.filter(([, c]) => c === campus).map(([id]) => id)

const rows = []
const q = (s) => (s === null ? 'NULL' : "'" + String(s).replace(/\\/g, '\\\\').replace(/'/g, "''") + "'")
function row(id, campus, category, title, description, price, status, published, seller) {
  rows.push(`(${id},${campus},${category},${q(title)},${q(description)},${price},'${status}',${published ? q(stamp(published)) : 'NULL'},${seller},1)`)
}

const randomCount = count - Object.keys(SPECIAL).length
for (let n = 0; n < randomCount; n++) {
  const id = FIRST_ID + n
  const campus = weighted([[1, 50], [2, 35], [3, 15]])
  const status = weighted([['ON_SALE', 70], ['PENDING', 8], ['DRAFT', 7], ['RESERVED', 5], ['SOLD', 7], ['REJECTED', 3]])
  const [name, category] = pick(goods)
  const title = (name + ' ' + pick(modifiers)).trim()
  const description = `${pick(places)}面交，${pick(extras)}。`.replace('，。', '。')
  const published = ['ON_SALE', 'RESERVED', 'SOLD'].includes(status) ? slot() : null
  const seller = campus === 1 && random() < 0.05 ? 3 : pick(sellersOf(campus))
  row(id, campus, category, title, description, pick(prices), status, published, seller)
}
const fixed = new Date(base - 30 * 60000)
row(SPECIAL.markup, 1, 3, '<b>加粗</b> 宿舍台灯', 'XSS 测试，不应渲染为粗体 <script>alert(1)</script>', 4500, 'ON_SALE', fixed, 2001)
row(SPECIAL.cpp, 1, 2, 'C++ Primer 第5版', '计算机楼面交，书角有折痕。', 3900, 'ON_SALE', fixed, 2002)
row(SPECIAL.gpu, 1, 1, '100% 新 RTX 3060 显卡', '附原盒，可当面测试。', 99900, 'ON_SALE', fixed, 2003)
row(SPECIAL.symbols, 1, 3, '50*50 收纳箱 a_b 款', '北区宿舍自取。', 1900, 'ON_SALE', fixed, 2004)
row(SPECIAL.otherCampus, 2, 1, '降噪耳机 松林专属', '松林校区自取。', 12800, 'ON_SALE', fixed, 2013)
row(SPECIAL.pending, 1, 3, '待审台灯 V06', '审核通过后立即可见。', 2600, 'PENDING', null, 3)
row(SPECIAL.price, 1, 3, '改价测试保温杯 V06', '用于缓存失效验证。', 3000, 'ON_SALE', fixed, 3)
row(SPECIAL.trade, 1, 4, '预约测试篮球 V06', '用于预约、取消、超时和成交。', 6600, 'ON_SALE', fixed, 3)
row(SPECIAL.withdraw, 1, 4, '下架测试瑜伽垫 V06', '用于翻页中下架。', 5200, 'ON_SALE', new Date(base - 1400 * 60000), 3)
row(SPECIAL.titleHit, 1, 1, '降噪耳机 头戴式 V06', '耳罩完好。', 15800, 'ON_SALE', fixed, 2005)
row(SPECIAL.descriptionHit, 1, 3, '旅行收纳包 V06', '附赠降噪耳机收纳包，可装充电器。', 2100, 'ON_SALE', fixed, 2006)
row(SPECIAL.queue, 1, 3, '队列失效测试台灯 V06', '用于独立缓存队列。', 2800, 'ON_SALE', fixed, 2007)
row(SPECIAL.broken, 1, 3, '缓存故障测试台灯 V06', '用于缓存故障回退。', 2900, 'ON_SALE', fixed, 2008)

const sql = [
  "INSERT IGNORE INTO campus VALUES (3,'枫林校区');",
  'INSERT IGNORE INTO app_user VALUES ' + sellers.map(([id, c]) => `(${id},${c})`).join(',') + ';',
]
for (let i = 0; i < rows.length; i += 500)
  sql.push(
    'INSERT INTO listing(id,campus_id,category_id,title,description,price_cent,status,published_at,seller_id,version) VALUES\n' +
      rows.slice(i, i + 500).join(',\n') + ';',
  )
if (out) writeFileSync(out, sql.join('\n') + '\n')
else process.stdout.write(sql.join('\n') + '\n')
if (out) console.log(`fixture seed=${seed} rows=${rows.length} -> ${out}`)
