// One request layer for H5 and the WeChat mini program.
// H5: same-origin '/api/v1' through the dev proxy or gateway; the browser keeps the refresh cookie.
// Mini program: VITE_API_BASE (a domain whitelisted in the WeChat console) and the refresh cookie is
// kept in storage and sent back by hand, because wx.request has no cookie jar.
import { reactive } from 'vue'

export type Profile = { id: string; username: string; campusId: number; campusName: string }
type Grant = { user: Profile; accessToken: string }
export class ApiError extends Error {
  constructor(public status: number, public reason: string) {
    super(reason)
  }
}

const BASE = (import.meta.env.VITE_API_BASE ?? '') + '/api/v1'
// Replaced at build time by uni (h5 / mp-weixin / ...).
const BROWSER = process.env.UNI_PLATFORM === 'h5'

export const session = reactive<{ profile?: Profile; ready: boolean }>({ ready: false })
let access = ''
let refreshing: Promise<boolean> | undefined

function send(path: string, method: string, body?: unknown, token?: string, cookie?: string) {
  return new Promise<UniApp.RequestSuccessCallbackResult>((resolve, reject) => {
    const header: Record<string, string> = { 'X-StarHub-Client': 'web' }
    if (body !== undefined) header['Content-Type'] = 'application/json'
    if (token) header.Authorization = 'Bearer ' + token
    if (cookie) header.Cookie = cookie
    uni.request({
      url: BASE + path,
      method: method as 'GET',
      data: body as object,
      header,
      timeout: 10000,
      success: resolve,
      fail: () => reject(new ApiError(0, '网络不可用，请稍后重试')),
    })
  })
}

function keepCookie(res: UniApp.RequestSuccessCallbackResult) {
  if (BROWSER) return
  const raw = (res.header?.['Set-Cookie'] ?? res.header?.['set-cookie'] ?? '') as string
  const match = /sh_refresh=([^;]*)/.exec(raw)
  if (match) uni.setStorageSync('sh_refresh', match[1])
}

function adopt(grant?: Grant) {
  session.profile = grant?.user
  access = grant?.accessToken ?? ''
  if (grant) uni.setStorageSync('sh_profile', JSON.stringify(grant.user))
  else {
    uni.removeStorageSync('sh_profile')
    uni.removeStorageSync('sh_refresh')
  }
}

function message(res: UniApp.RequestSuccessCallbackResult) {
  const data = res.data as { message?: string } | undefined
  return data?.message ?? '服务暂时不可用'
}

export async function login(username: string, password: string, campusId: number) {
  const device = BROWSER ? '手机网页' : '微信小程序'
  const res = await send('/auth/login', 'POST', { username, password, campusId, device })
  if (res.statusCode !== 200)
    throw new ApiError(res.statusCode, res.statusCode === 401 ? '校区、账号或密码不正确'
      : res.statusCode === 429 ? '操作频繁，请稍后再试' : message(res))
  keepCookie(res)
  adopt((res.data as { data: Grant }).data)
}

/** Rotates the refresh cookie. Resolves false when the session is gone (logged out elsewhere, expired). */
export function refresh(): Promise<boolean> {
  refreshing ??= (async () => {
    const stored = BROWSER ? undefined : uni.getStorageSync('sh_refresh')
    if (!BROWSER && !stored) return false
    const res = await send('/auth/refresh', 'POST', undefined, undefined, stored ? 'sh_refresh=' + stored : undefined)
    if (res.statusCode !== 200) {
      adopt()
      return false
    }
    keepCookie(res)
    adopt((res.data as { data: Grant }).data)
    return true
  })().finally(() => (refreshing = undefined))
  return refreshing
}

/** Restores a session on launch. */
export async function restore() {
  try {
    if (uni.getStorageSync('sh_profile') || BROWSER) await refresh()
  } catch {
    // offline: stay signed out, pages show the login entry
  } finally {
    session.ready = true
  }
}

export async function logout() {
  try {
    await send('/auth/logout', 'POST', undefined, access)
  } finally {
    adopt()
  }
}

export async function api<T>(path: string, options: { method?: string; body?: unknown; key?: string } = {}): Promise<T> {
  const method = options.method ?? (options.body !== undefined ? 'POST' : 'GET')
  const attempt = () => new Promise<UniApp.RequestSuccessCallbackResult>((resolve, reject) => {
    const header: Record<string, string> = { 'X-StarHub-Client': 'web', Authorization: 'Bearer ' + access }
    if (options.body !== undefined) header['Content-Type'] = 'application/json'
    if (options.key) header['Idempotency-Key'] = options.key
    uni.request({
      url: BASE + path, method: method as 'GET', data: options.body as object, header, timeout: 10000,
      success: resolve, fail: () => reject(new ApiError(0, '网络不可用，请稍后重试')),
    })
  })
  let res = await attempt()
  if (res.statusCode === 401 && (await refresh())) res = await attempt()
  if (res.statusCode === 401) throw new ApiError(401, '请重新登录')
  if (res.statusCode >= 400) {
    throw new ApiError(res.statusCode, res.statusCode === 429 ? '操作太频繁，请稍后再试' : message(res))
  }
  return (res.data as { data: T }).data
}

/** A fresh idempotency key; reuse the same one when retrying the same tap. */
export function newKey() {
  return Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 12)
}
