// Thin wrappers over the Tauri commands the Rust side exposes. Every call already returns the
// unwrapped `data` payload (or throws), so there is no response envelope to peel here. `api()` is the
// one passthrough command for everything under /api/v1; the rest are local-first helpers: a disk
// cache for the conversation list and message pages, the native file picker, chunked upload/download
// with progress channels, and a background notification. Every account-scoped command carries the
// signed-in user's id as `account` so a stale call from a previous session (or a different user on
// the same device) can never write into the wrong one's state.
import { invoke, Channel } from '@tauri-apps/api/core'
import type { Conversation, Message } from './im/types'

export { Channel }

export type Profile = {
  id: string
  username: string
  campusId: number
  campusName: string
  // V0.24 account center
  nickname?: string
  avatar?: string | null
  deleteAfter?: string | null
}

export function login(username: string, password: string, campusId: number) {
  return invoke<Profile>('login', { username, password, campusId })
}

// V0.14 QR sign-in: Rust keeps the ticket secret; the page only sees the code for the QR image.
export type QrTicket = { code: string; expiresIn: number; expiresAt: string }
export type QrPoll = { state: 'PENDING' | 'SCANNED' | 'REJECTED' | 'EXPIRED' | 'CONFIRMED'; scannedBy?: string; user?: Profile }

export function qrStart() {
  return invoke<QrTicket>('qr_start')
}

export function qrPoll() {
  return invoke<QrPoll>('qr_poll')
}

export function restore() {
  return invoke<Profile | null>('restore')
}

export function logout() {
  return invoke<void>('logout')
}

export function api<T>(account: string, path: string, method = 'GET', body: object | null = null) {
  return invoke<T>('api', { account, path, method, body })
}

export function cachedList(account: string) {
  return invoke<Conversation[]>('cached_list', { account })
}

export function saveList(account: string, items: Conversation[]) {
  return invoke<void>('save_list', { account, items })
}

export function cachedMessages(account: string, conversationId: string) {
  return invoke<{ items: Message[]; cursor: number }>('cached_messages', { account, conversationId })
}

export function saveMessages(account: string, conversationId: string, items: Message[]) {
  return invoke<number>('save_messages', { account, conversationId, items })
}

export type ChosenFile = { handle: string; name: string; size: number }

export function chooseFile(account: string) {
  return invoke<ChosenFile | null>('choose_file', { account })
}

export function startUpload(
  account: string,
  conversationId: string,
  handle: string,
  onProgress: Channel<number>,
) {
  return invoke<string>('start_upload', { account, conversationId, handle, onProgress })
}

export function downloadFile(
  account: string,
  fileId: string,
  name: string,
  sha256: string,
  onProgress: Channel<number>,
) {
  return invoke<void>('download', { account, fileId, name, sha256, onProgress })
}

export function notify(account: string, title: string, body: string) {
  return invoke<void>('notify', { account, title, body })
}
