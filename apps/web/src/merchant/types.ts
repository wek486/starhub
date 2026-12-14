// V0.13 merchant workbench types (marketing service /api/v1/merchant/**).
export type Shop = { shopId: string; shopName: string; timezone: string; role: string }
export type Application = {
  id: string
  shopName: string
  category: string
  address: string
  intro: string
  state: 'PENDING' | 'APPROVED' | 'REJECTED' | 'WITHDRAWN'
  reviewReason: string
  shopId: string | null
  createdAt: string
}
export type LedgerRow = {
  redemptionId: string
  campaignTitle: string
  code: string
  staffUserId: string
  staffName: string
  redeemedAtLocal: string
}
export type Ledger = { from: string; to: string; ownOnly: boolean; total: number; items: LedgerRow[]; nextCursor: string | null }
export type Report = {
  from: string
  to: string
  redeemed: number
  timezone: string
  days: { date: string; redeemed: number }[]
  staff: { userId: string; name: string; redeemed: number }[]
  campaigns: { campaignId: string; title: string; state: string; total: number; claimed: number; redeemed: number }[]
}
export type Staff = { userId: string; name: string; role: string; state: 'ACTIVE' | 'DISABLED'; joinedAt: string; me: boolean }
export type Campaign = {
  id: string
  title: string
  state: string
  total: number
  remaining: number
  startAt: string
  endAt: string
  voucherExpiresAt: string
}

export const CATEGORIES: Record<string, string> = {
  FOOD: '餐饮', DRINK: '饮品', PRINT: '打印复印', STATIONERY: '文具', SERVICE: '生活服务', OTHER: '其他',
}
export const CAMPAIGN_STATE: Record<string, string> = { DRAFT: '草稿·待平台预热', READY: '已预热', LIVE: '进行中', ENDED: '已结束' }

/** yyyy-MM-dd of a date in the browser's calendar, shifted by days. */
export function day(offset = 0) {
  const d = new Date(Date.now() + offset * 86400000)
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}
export function reason(e: unknown, fallback: string) {
  if (e instanceof Error && e.message === '401') return '登录已失效，请重新登录。'
  if (e instanceof Error && 'reason' in e && typeof e.reason === 'string' && e.reason) return e.reason
  return fallback
}
export const shopPath = (shop: Shop, rest: string) => '/merchant/shops/' + encodeURIComponent(shop.shopId) + rest
