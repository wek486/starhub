// V0.14: unread counts for the header bell, refreshed on navigation and every 30 s while visible.
import { reactive } from 'vue'
import { api } from './auth'

export type Notice = { id: string; kind: string; title: string; body: string; link: string; read: boolean; createdAt: string }
export type Unread = { total: number; byKind: Record<string, number> }
export type NoticePage = { unread: Unread; items: Notice[]; nextBefore: string | null }

export const notices = reactive<{ unread: Unread }>({ unread: { total: 0, byKind: {} } })

export async function refreshUnread() {
  try {
    notices.unread = await api<Unread>('/me/notifications/unread')
  } catch {
    // keep the last count; the bell is a hint, not a source of truth
  }
}

let timer = 0
export function watchUnread() {
  refreshUnread()
  clearInterval(timer)
  timer = window.setInterval(() => {
    if (document.visibilityState === 'visible') refreshUnread()
  }, 30000)
  return () => clearInterval(timer)
}
