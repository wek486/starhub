import { api, profile } from './auth'

export type Order = {
  id: string
  listingId: string
  buyerId: string
  sellerId: string
  title: string
  description: string
  priceCent: number
  images: { id: string }[]
  createdAt: string
  expiresAt: string | null
  state:
    | 'RESERVED'
    | 'CANCELLED'
    | 'EXPIRED'
    | 'HANDED_OVER'
    | 'MANUAL_REVIEW'
    | 'COMPLETED'
}

export async function trade(path: string, data?: object) {
  const body = JSON.stringify(data)
  // Keep the same key on reload if a response was lost.
  const slot = 'trade:' + profile.value!.id + ':' + path + ':' + (body ?? '')
  const key = sessionStorage.getItem(slot) ?? crypto.randomUUID()
  sessionStorage.setItem(slot, key)
  try {
    const order = await api<Order>(path, {
      method: 'POST',
      headers: { 'Idempotency-Key': key },
      body,
      signal: AbortSignal.timeout(12000),
    })
    sessionStorage.removeItem(slot)
    return order
  } catch (e) {
    if (e instanceof Error && /^4\d\d$/.test(e.message))
      sessionStorage.removeItem(slot)
    throw e
  }
}
export function tradeError(error: unknown) {
  if (error instanceof Error && error.message === '409')
    return '商品或订单状态已变化，请刷新查看最新结果。'
  if (
    error instanceof Error &&
    'reason' in error &&
    typeof error.reason === 'string'
  )
    return error.reason
  return '未能确认操作结果，请检查订单后再试。'
}
