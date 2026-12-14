export const yuan = (cent: number) => '¥' + (cent / 100).toFixed(cent % 100 ? 2 : 0)

export function ago(iso: string) {
  const s = Math.max(0, (Date.now() - Date.parse(iso)) / 1000)
  if (s < 60) return '刚刚'
  if (s < 3600) return Math.floor(s / 60) + ' 分钟前'
  if (s < 86400) return Math.floor(s / 3600) + ' 小时前'
  return Math.floor(s / 86400) + ' 天前'
}

export function left(iso: string) {
  const s = Math.round((Date.parse(iso) - Date.now()) / 1000)
  if (s <= 0) return '已到期'
  if (s < 60) return s + ' 秒'
  if (s < 3600) return Math.ceil(s / 60) + ' 分钟'
  return Math.floor(s / 3600) + ' 小时 ' + Math.ceil((s % 3600) / 60) + ' 分'
}

export const ERRAND_STATE: Record<string, { text: string; tone: string }> = {
  OPEN: { text: '待接单', tone: 'blue' },
  ACCEPTED: { text: '待取件', tone: 'amber' },
  PICKED_UP: { text: '配送中', tone: 'amber' },
  DELIVERED: { text: '待确认', tone: 'green' },
  COMPLETED: { text: '已完成', tone: 'gray' },
  CANCELLED: { text: '已取消', tone: 'gray' },
  EXPIRED: { text: '已过期', tone: 'gray' },
  MANUAL_REVIEW: { text: '人工核实', tone: 'red' },
}

export const RUNNER_STATE: Record<string, string> = {
  PENDING: '审核中',
  APPROVED: '已通过',
  REJECTED: '未通过',
  SUSPENDED: '已停用',
}

export function toast(title: string) {
  uni.showToast({ title, icon: 'none', duration: 2200 })
}

export const KIND: Record<string, { text: string; tone: string }> = {
  POST: { text: '帖子', tone: 'blue' },
  LOST: { text: '寻物', tone: 'amber' },
  FOUND: { text: '招领', tone: 'green' },
}

export function when(iso: string) {
  const d = new Date(iso)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getMonth() + 1}月${d.getDate()}日 ${pad(d.getHours())}:${pad(d.getMinutes())}`
}
