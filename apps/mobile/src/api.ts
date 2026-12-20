// One request layer for H5 and the WeChat mini program.
// H5: same-origin '/api/v1' through the dev proxy or gateway; the browser keeps the refresh cookie.
// Mini program: VITE_API_BASE (a domain whitelisted in the WeChat console) and the refresh cookie is
// kept in storage and sent back by hand, because wx.request has no cookie jar.
import { reactive } from 'vue'

export type Profile = {
  id: string; username: string; campusId: number; campusName: string
  // V0.24: '' means "show the username"; avatar is a media id
  nickname?: string; avatar?: string | null; deleteAfter?: string | null
}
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
  const cookies = (res as { cookies?: string[] }).cookies ?? []
  const raw = [res.header?.['Set-Cookie'], res.header?.['set-cookie'], ...cookies].join(';')
  const match = /(?:^|[;,]\s*)sh_refresh=([^;,]*)/.exec(raw)
  if (match) uni.setStorageSync('sh_refresh', match[1])
  else uni.removeStorageSync('sh_refresh')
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

export type WechatStatus = { configured: boolean; bound: boolean; boundAt?: string | null }

/** A fresh one-use wx.login code (also the WeChat proof for sensitive account changes). */
export async function wechatCode(): Promise<string> {
  // #ifdef MP-WEIXIN
  return new Promise((resolve, reject) => uni.login({
    provider: 'weixin',
    success: res => res.code ? resolve(res.code) : reject(new Error('未取得微信凭证，请重试')),
    fail: () => reject(new Error('微信登录失败，请重试或使用账号登录')),
  }))
  // #endif
  // #ifndef MP-WEIXIN
  throw new Error('请在微信小程序中操作')
  // #endif
}

// A fresh one-use code is requested for each operation. Never accept an identity from the UI.
export async function loginWechat(registrationCampus?: number): Promise<boolean> {
  const code = await wechatCode()
  const res = await send('/auth/wechat', 'POST', registrationCampus ? { code, registrationCampus } : { code })
  if (res.statusCode !== 200) throw new ApiError(res.statusCode, message(res))
  const result = (res.data as { data: { needsRegistration: boolean; grant?: Grant } }).data
  if (result.needsRegistration) return false
  if (!result.grant?.accessToken) throw new Error('登录未完成，请重试')
  keepCookie(res)
  adopt(result.grant)
  return true
}

export async function bindWechat(password: string, replace = false) {
  return api<WechatStatus>('/me/wechat', { body: { code: await wechatCode(), password, replace } })
}

/** Keeps the signed-in profile (name, avatar) in step after an account-center change. */
export function patchProfile(changes: Partial<Profile>) {
  if (!session.profile) return
  session.profile = { ...session.profile, ...changes }
  uni.setStorageSync('sh_profile', JSON.stringify(session.profile))
}

/** Public endpoints of password recovery (no session). */
export async function publicPost<T>(path: string, body: unknown): Promise<T> {
  const res = await send(path, 'POST', body)
  if (res.statusCode !== 200)
    throw new ApiError(res.statusCode, res.statusCode === 429 ? '操作太频繁，请稍后再试' : message(res))
  return (res.data as { data: T }).data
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
let restoration: Promise<void> | undefined
export function restore() {
  return restoration ??= restoreSession()
}
async function restoreSession() {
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

// Photos need the access token, so <image src> cannot load them directly: download each once and keep
// the local path (a blob URL in H5, a temp file in the mini program).
const photos = new Map<string, Promise<string>>()
export function photo(id: string): Promise<string> {
  let found = photos.get(id)
  if (!found) {
    const attempt = () => new Promise<UniApp.DownloadSuccessData>((resolve, reject) => {
      uni.downloadFile({
        url: BASE + '/media/' + encodeURIComponent(id), header: { 'X-StarHub-Client': 'web', Authorization: 'Bearer ' + access },
        success: resolve, fail: () => reject(new ApiError(0, '图片加载失败')),
      })
    })
    found = (async () => {
      let res = await attempt()
      if (res.statusCode === 401 && (await refresh())) res = await attempt()
      if (res.statusCode !== 200) throw new ApiError(res.statusCode, '图片加载失败')
      return res.tempFilePath
    })()
    photos.set(id, found)
    found.catch(() => photos.delete(id))
  }
  return found
}

/** Uploads one JPEG or PNG and returns its media id. */
export async function uploadPhoto(filePath: string): Promise<string> {
  const attempt = () => new Promise<UniApp.UploadFileSuccessCallbackResult>((resolve, reject) => {
    uni.uploadFile({
      url: BASE + '/media', filePath, name: 'file', header: { 'X-StarHub-Client': 'web', Authorization: 'Bearer ' + access },
      success: resolve, fail: () => reject(new ApiError(0, '图片上传失败')),
    })
  })
  let res = await attempt()
  if (res.statusCode === 401 && (await refresh())) res = await attempt()
  if (res.statusCode !== 200) {
    let reason = '图片上传失败'
    try { reason = JSON.parse(res.data).message ?? reason } catch { /* not JSON */ }
    throw new ApiError(res.statusCode, reason)
  }
  return JSON.parse(res.data).data.id
}

/** A fresh idempotency key; reuse the same one when retrying the same tap. */
export function newKey() {
  return Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 12)
}

export async function publishDiningItem(filePath: string, formData: Record<string,string>, key: string) {
  const attempt = () => new Promise<UniApp.UploadFileSuccessCallbackResult>((resolve,reject) => {
    uni.uploadFile({
      url: BASE + '/marketing/dining/items', filePath, name: 'file', formData,
      header: { Authorization: 'Bearer ' + access, 'X-StarHub-Client': 'web', 'Idempotency-Key': key },
      success: resolve, fail: () => reject(new Error('上传失败，请重试')),
    })
  })
  let res = await attempt()
  if (res.statusCode === 401 && await refresh()) res = await attempt()
  if (res.statusCode !== 200) {
    let reason = '上传失败，请使用 5 MB 以内的 JPEG 或 PNG'
    try { reason = JSON.parse(res.data).message || reason } catch { /* non-JSON gateway response */ }
    throw new Error(reason)
  }
}

export async function diningPhoto(id: number) {
  const attempt = () => new Promise<UniApp.DownloadSuccessData>((resolve,reject) => {
    uni.downloadFile({
      url: BASE + '/marketing/dining/items/' + id + '/photo',
      header: { Authorization: 'Bearer ' + access, 'X-StarHub-Client': 'web' },
      success: resolve, fail: () => reject(new Error('图片加载失败')),
    })
  })
  let res = await attempt()
  if (res.statusCode === 401 && await refresh()) res = await attempt()
  if (res.statusCode !== 200) throw new Error('图片不可见')
  return res.tempFilePath
}
