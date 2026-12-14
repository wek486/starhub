// Display helpers for the chat. Times arrive as ISO instants (UTC) and show in the system's zone.
export const money = (cent: number) => Number((cent / 100).toFixed(2))

function pad(n: number) {
  return String(n).padStart(2, '0')
}

export function clock(iso: string) {
  const d = new Date(iso)
  return pad(d.getHours()) + ':' + pad(d.getMinutes())
}

/** List time: today shows the clock, this year shows month and day, older shows the year. */
export function when(iso: string, now = new Date()) {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return ''
  if (d.toDateString() === now.toDateString()) return clock(iso)
  const y = new Date(now)
  y.setDate(now.getDate() - 1)
  if (d.toDateString() === y.toDateString()) return '昨天'
  if (d.getFullYear() === now.getFullYear()) return d.getMonth() + 1 + '月' + d.getDate() + '日'
  return d.getFullYear() + '/' + (d.getMonth() + 1) + '/' + d.getDate()
}

/** Separator inside a chat: shown before a message that follows a pause of five minutes or more. */
export function stamp(iso: string, now = new Date()) {
  const day = when(iso, now)
  return day === clock(iso) ? day : day + ' ' + clock(iso)
}

export function badge(n: number) {
  return n > 99 ? '99+' : String(n)
}

/** Human file size for attachment chips. */
export function bytes(n: number) {
  if (!Number.isFinite(n) || n < 0) return ''
  if (n < 1024) return n + ' B'
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB'
  return (n / (1024 * 1024)).toFixed(1) + ' MB'
}

/** Best-effort text out of a Tauri invoke rejection, which may be a plain string or an Error. */
export function errorText(e: unknown, fallback: string) {
  if (typeof e === 'string' && e) return e
  const m = (e as { message?: string } | undefined)?.message
  return m && m !== '[object Object]' ? m : fallback
}
