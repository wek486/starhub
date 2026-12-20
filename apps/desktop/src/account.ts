// V0.24 account center: shapes and wording shared with the mini program and web (apps/mobile/src/account.ts).
export type Privacy = { profileVisibility: 'PUBLIC' | 'CAMPUS' | 'PRIVATE'; showListings: boolean; showGender: boolean; loginAlertEmail: boolean }
export type Account = {
  id: string; username: string; usernameEditable: boolean; campusId: number; campusName: string
  nickname: string; bio: string; gender: Gender; avatar: string | null; passwordSet: boolean
  wechat: { configured: boolean; bound: boolean; boundAt: string | null }
  email: { address: string; verifiedAt: string } | null
  privacy: Privacy; deleteAfter: string | null; mailConfigured: boolean
}
export type Gender = 'UNKNOWN' | 'MALE' | 'FEMALE' | 'OTHER'
export type LoginEntry = { id: string; method: string; device: string; network: string; success: boolean; reason: string; risk: string; at: string }
export type Device = { sid: string; name: string; loginTime: number; current: boolean; method?: string; network?: string }
export type Blocked = { userId: string; name: string; avatar: string | null; blockedAt: string }
export type Homepage = {
  id: string; username: string; nickname: string; bio: string; gender: Gender; avatar: string | null; campusName: string
  self: boolean; blockedByMe: boolean; limited: boolean; listings: { id: string; title: string; priceCent: number; image: string | null }[]
}

export const GENDER: Record<Gender, string> = { UNKNOWN: '保密', MALE: '男', FEMALE: '女', OTHER: '其他' }
export const VISIBILITY = { PUBLIC: '所有人', CAMPUS: '同校区同学', PRIVATE: '仅自己' } as const
export const METHOD: Record<string, string> = { PASSWORD: '账号密码', WECHAT: '微信', QR: '扫码' }
export const FAILURE: Record<string, string> = { BAD_PASSWORD: '密码错误', WRONG_CAMPUS: '校区不符', DISABLED: '账号已停用' }
export const RISK: Record<string, string> = { NEW_DEVICE: '新设备', UNUSUAL: '异常登录' }

/** Same rule as the server: 8-64 characters, two kinds of characters, not containing the account name. */
export function passwordProblem(password: string, username = ''): string {
  if (password.length < 8) return '密码至少 8 位'
  if ([...password].length > 64) return '密码最多 64 位'
  if (password !== password.trim()) return '密码首尾不能是空格'
  const kinds = [/\p{L}/u, /\p{N}/u, /[^\p{L}\p{N}]/u].filter((r) => r.test(password)).length
  if (kinds < 2) return '密码需包含字母、数字、符号中的至少两种'
  if (username.length >= 4 && password.toLowerCase().includes(username.toLowerCase())) return '密码不能包含账号名'
  return ''
}

export const displayName = (p: { nickname?: string; username: string }) => p.nickname || p.username
export const when = (iso: string | number) =>
  new Date(iso).toLocaleString('zh-CN', { year: 'numeric', month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' })
