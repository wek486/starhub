// Display helpers for the chat. Times arrive as ISO instants (UTC) and show in the browser's zone.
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
