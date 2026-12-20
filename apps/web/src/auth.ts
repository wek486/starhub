import { ref } from 'vue'

type Profile = {
  id: string
  username: string
  campusId: number
  campusName: string
  // V0.24 account center
  nickname?: string
  avatar?: string | null
  deleteAfter?: string | null
}
type Grant = { user: Profile; accessToken: string }
export const profile = ref<Profile>()
let access = ''
let pending: Promise<void> | undefined
const channel = new BroadcastChannel('starhub-session')
channel.onmessage = () => {
  location.reload()
}

function save(data?: Grant) {
  profile.value = data?.user
  access = data?.accessToken ?? ''
}

async function exchange(path: string, body?: object) {
  const response = await fetch('/api/v1/auth/' + path, {
    method: 'POST',
    headers: { 'X-StarHub-Client': 'web', 'Content-Type': 'application/json' },
    body: body ? JSON.stringify(body) : undefined,
    signal: AbortSignal.timeout(8000),
  })
  if (response.status === 401 && path === 'refresh') {
    save()
    return
  }
  if (!response.ok) {
    // V0.24: a disabled account answers 403 with the reason set by the admin.
    const reason = response.status === 403 ? (await response.json().catch(() => null))?.message : ''
    throw Error(
      reason ||
        (response.status === 401
          ? '校区、账号或密码不正确'
          : response.status === 429
            ? '操作频繁，请稍后再试'
            : '登录服务暂时不可用'),
    )
  }
  const data: Grant = (await response.json()).data
  save(data)
}

function deviceName() {
  return (
    (/Mobile|Android/.test(navigator.userAgent) ? '手机' : '电脑') +
    ' · ' +
    (/Edg/.test(navigator.userAgent)
      ? 'Edge'
      : /Chrome/.test(navigator.userAgent)
        ? 'Chrome'
        : '浏览器')
  )
}

export async function login(
  username: string,
  password: string,
  campusId: number,
) {
  const device = deviceName()
  await navigator.locks.request('starhub-refresh', () =>
    exchange('login', { username, password, campusId, device }),
  )
  channel.postMessage('login')
}

// V0.14 QR sign-in: this page asks for a ticket (code for the QR image, secret kept here), then
// polls until a signed-in phone confirms. The poll that sees the confirmation receives the session
// (refresh cookie included) exactly like a password login.
export type QrTicket = { code: string; secret: string; expiresIn: number; expiresAt: string }
export type QrState = { state: 'PENDING' | 'SCANNED' | 'REJECTED' | 'CONFIRMED'; scannedBy?: string; grant?: Grant }

async function qrCall<T>(path: string, body: object): Promise<T> {
  const response = await fetch('/api/v1/auth/' + path, {
    method: 'POST',
    headers: { 'X-StarHub-Client': 'web', 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
    signal: AbortSignal.timeout(8000),
  })
  const result = await response.json().catch(() => null)
  if (!response.ok)
    throw Object.assign(Error(result?.message ?? (response.status === 429 ? '操作频繁，请稍后再试' : '登录服务暂时不可用')), {
      status: response.status,
    })
  return result.data
}

export function qrStart() {
  return qrCall<QrTicket>('qr', { device: deviceName() + ' · 扫码' })
}

export async function qrPoll(ticket: QrTicket) {
  const result = await navigator.locks.request('starhub-refresh', async () => {
    const r = await qrCall<QrState>('qr/poll', { code: ticket.code, secret: ticket.secret })
    if (r.state === 'CONFIRMED' && r.grant) save(r.grant)
    return r
  })
  if (result.state === 'CONFIRMED') channel.postMessage('login')
  return result
}

// V0.24 password recovery: the two calls that work without a session.
export async function publicPost(path: string, body: object) {
  const response = await fetch('/api/v1' + path, {
    method: 'POST',
    headers: { 'X-StarHub-Client': 'web', 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
    signal: AbortSignal.timeout(8000),
  })
  const result = await response.json().catch(() => null)
  if (!response.ok) throw Error(result?.message ?? (response.status === 429 ? '操作频繁，请稍后再试' : '服务暂时不可用'))
  return result?.data
}

/** Keeps the header in step after the account center changes the name, avatar or deletion state. */
export function patchProfile(change: Partial<Profile>) {
  if (profile.value) profile.value = { ...profile.value, ...change }
}

/** The server's message for a failed call, for showing to the user. */
export function failure(e: unknown, fallback = '操作未完成，请稍后重试') {
  const reason = (e as { reason?: string })?.reason
  return reason || (e instanceof Error && e.message === '429' ? '操作频繁，请稍后再试' : fallback)
}

export function refresh() {
  // Serialise refresh cookie rotation across tabs on this origin.
  pending ??= navigator.locks
    .request('starhub-refresh', () => exchange('refresh'))
    .then(() => {})
    .finally(() => (pending = undefined))
  return pending
}

async function authenticated(
  path: string,
  options: RequestInit = {},
): Promise<Response> {
  const send = () =>
    fetch('/api/v1' + path, {
      ...options,
      headers: {
        ...Object.fromEntries(new Headers(options.headers)),
        Authorization: 'Bearer ' + access,
        'X-StarHub-Client': 'web',
        ...(typeof options.body === 'string'
          ? { 'Content-Type': 'application/json' }
          : {}),
      },
    })
  const original = profile.value?.id
  const token = access
  let response = await send()
  if (response.status === 401) {
    if (access === token) await refresh()
    if (!profile.value || profile.value.id !== original) throw Error('401')
    response = await send()
  }
  if (!response.ok) {
    const result = await response.json().catch(() => null)
    // V0.8: status and Retry-After (seconds) let callers back off on 429 and retry with the same
    // Idempotency-Key.
    throw Object.assign(Error(String(response.status)), {
      reason: result?.message,
      data: result?.data,
      status: response.status,
      retryAfter: Number(response.headers.get('Retry-After')) || 0,
    })
  }
  return response
}

export async function api<T>(
  path: string,
  options: RequestInit = {},
): Promise<T> {
  return (await (await authenticated(path, options)).json()).data
}

export async function photo(id: string, signal: AbortSignal) {
  return (
    await authenticated('/media/' + encodeURIComponent(id), { signal })
  ).blob()
}

export async function imFile(id: string, signal: AbortSignal) {
  return (await authenticated('/im/files/' + encodeURIComponent(id) + '/download', { signal })).blob()
}

export async function logout() {
  await api('/auth/logout', { method: 'POST' })
  save()
  location.hash = ''
  channel.postMessage('logout')
}
