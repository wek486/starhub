// Session state for the desktop shell. Login/restore/logout are the only three commands that are not
// account-scoped (restore has no account yet to scope to; logout just drops whatever is current), so
// they take exactly the arguments the Rust side expects and nothing else.
import { reactive } from 'vue'
import { login as apiLogin, logout as apiLogout, restore as apiRestore, qrPoll as apiQrPoll } from './api'
import type { Profile } from './api'

export const session = reactive<{ profile: Profile | null }>({
  profile: null,
})

/** Reads back whatever session Rust kept on disk (device-remembered login), or null. */
export async function restore() {
  session.profile = await apiRestore()
  return session.profile
}

export async function login(username: string, password: string, campusId: number) {
  session.profile = await apiLogin(username, password, campusId)
  return session.profile
}

/** One poll of the QR ticket; a confirmed ticket signs this app in. */
export async function qrPoll() {
  const r = await apiQrPoll()
  if (r.state === 'CONFIRMED' && r.user) session.profile = r.user
  return r
}

export async function logout() {
  try {
    await apiLogout()
  } finally {
    session.profile = null
  }
}
