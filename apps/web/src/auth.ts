import { ref } from 'vue'

type Profile = {
  id: string
  username: string
  campusId: number
  campusName: string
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
  if (!response.ok)
    throw Error(
      response.status === 401
        ? '校区、账号或密码不正确'
        : response.status === 429
          ? '操作频繁，请稍后再试'
          : '登录服务暂时不可用',
    )
  const data: Grant = (await response.json()).data
  save(data)
}

export async function login(
  username: string,
  password: string,
  campusId: number,
) {
  const device =
    (/Mobile|Android/.test(navigator.userAgent) ? '手机' : '电脑') +
    ' · ' +
    (/Edg/.test(navigator.userAgent)
      ? 'Edge'
      : /Chrome/.test(navigator.userAgent)
        ? 'Chrome'
        : '浏览器')
  await navigator.locks.request('starhub-refresh', () =>
    exchange('login', { username, password, campusId, device }),
  )
  channel.postMessage('login')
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
