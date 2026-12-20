<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api } from '../api'
import { session } from '../auth'
import {
  FAILURE, GENDER, METHOD, RISK, VISIBILITY, displayName, passwordProblem, when,
  type Account, type Blocked, type Device, type Gender, type LoginEntry, type Privacy,
} from '../account'

// V0.24 desktop 个人中心: the same account center as the web and mini program, minus what the desktop
// shell does not carry (avatar upload, email, WeChat, deletion): those stay on the web page and in the
// mini program. Every call goes through the Rust `api` allowlist.
const emit = defineEmits<{ close: [] }>()
type Tab = 'profile' | 'security' | 'privacy'
const tab = ref<Tab>('profile')
const account = ref<Account>()
const devices = ref<Device[]>([])
const logins = ref<LoginEntry[]>([])
const nextBefore = ref<string | null>(null)
const blocks = ref<Blocked[]>([])
const busy = ref(false)
const error = ref('')
const notice = ref('')
const nickname = ref(''), bio = ref(''), gender = ref<Gender>('UNKNOWN')
const current = ref(''), newPassword = ref(''), repeat = ref('')
const me = computed(() => session.profile!.id)
const call = <T,>(path: string, method = 'GET', body: object | null = null) => api<T>(me.value, path, method, body)

function fill(a: Account) {
  account.value = a
  nickname.value = a.nickname
  bio.value = a.bio
  gender.value = a.gender
  if (session.profile) session.profile = { ...session.profile, username: a.username, nickname: a.nickname }
}
async function run(job: () => Promise<string | void>) {
  if (busy.value) return
  busy.value = true
  error.value = notice.value = ''
  try {
    notice.value = (await job()) || ''
  } catch (e) {
    error.value = typeof e === 'string' ? e : e instanceof Error ? e.message : '操作未完成，请稍后重试'
  } finally {
    busy.value = false
  }
}
onMounted(() =>
  run(async () => {
    const [a, d, h, b] = await Promise.all([
      call<Account>('/me/account'),
      call<Device[]>('/me/sessions'),
      call<{ items: LoginEntry[]; nextBefore: string | null }>('/me/logins?limit=10'),
      call<Blocked[]>('/me/blocks'),
    ])
    fill(a)
    devices.value = d
    logins.value = h.items
    nextBefore.value = h.nextBefore
    blocks.value = b
  }),
)
function show(t: Tab) {
  tab.value = t
  error.value = notice.value = ''
}

const saveProfile = () =>
  run(async () => {
    if ([...nickname.value.trim()].length > 20) throw Error('昵称最多 20 字')
    if ([...bio.value.trim()].length > 120) throw Error('个人简介最多 120 字')
    fill(await call<Account>('/me/profile', 'PUT', { nickname: nickname.value, bio: bio.value, gender: gender.value, avatarId: account.value?.avatar ?? null }))
    return '资料已保存'
  })
const savePassword = () =>
  run(async () => {
    if (!account.value?.passwordSet) throw Error('该账号还没有登录密码，请先在微信小程序中设置')
    if (!current.value) throw Error('请输入当前密码')
    const problem = passwordProblem(newPassword.value, account.value.username)
    if (problem) throw Error(problem)
    if (newPassword.value !== repeat.value) throw Error('两次输入的新密码不一致')
    fill(await call<Account>('/me/password', 'POST', { current: current.value, password: newPassword.value, username: null }))
    current.value = newPassword.value = repeat.value = ''
    devices.value = await call<Device[]>('/me/sessions')
    return '密码已修改，其他设备已退出登录'
  })
const removeDevice = (d: Device) =>
  run(async () => {
    await call('/me/sessions/' + d.sid, 'DELETE')
    devices.value = devices.value.filter((x) => x.sid !== d.sid)
    return '已移除 ' + d.name
  })
const signOutOthers = () =>
  run(async () => {
    const r = await call<{ ended: number }>('/me/sessions/revoke-others', 'POST', {})
    devices.value = devices.value.filter((d) => d.current)
    return r.ended ? '已退出 ' + r.ended + ' 台设备' : '没有其他设备'
  })
const more = () =>
  run(async () => {
    const h = await call<{ items: LoginEntry[]; nextBefore: string | null }>('/me/logins?limit=10&before=' + nextBefore.value)
    logins.value.push(...h.items)
    nextBefore.value = h.nextBefore
  })
async function savePrivacy(change: Partial<Privacy>) {
  const a = account.value
  if (!a) return
  const before = a.privacy
  a.privacy = { ...before, ...change }
  await run(async () => {
    try {
      a.privacy = (await call<Account>('/me/privacy', 'PUT', a.privacy)).privacy
    } catch (e) {
      a.privacy = before
      throw e
    }
  })
}
const unblock = (b: Blocked) =>
  run(async () => {
    blocks.value = await call<Blocked[]>('/me/blocks/' + b.userId, 'DELETE')
    return '已将 ' + b.name + ' 移出黑名单'
  })
const outcome = (e: LoginEntry) => (e.success ? RISK[e.risk] || '登录成功' : FAILURE[e.reason] || '登录失败')
const tone = (e: LoginEntry) => (!e.success ? 'bad' : e.risk === 'UNUSUAL' ? 'warn' : e.risk ? 'new' : '')
</script>

<template>
  <div class="ac-mask" @click.self="emit('close')">
    <section class="ac-panel" role="dialog" aria-modal="true" aria-labelledby="ac-title">
      <header>
        <div>
          <h2 id="ac-title">个人中心</h2>
          <small v-if="account">{{ displayName(account) }} · 星集号 {{ account.username }} · {{ account.campusName }}</small>
        </div>
        <button type="button" class="ghost" @click="emit('close')">关闭</button>
      </header>
      <nav role="tablist">
        <button v-for="[id, name] in ([['profile', '个人资料'], ['security', '账号与安全'], ['privacy', '隐私与黑名单']] as const)" :key="id"
          role="tab" :aria-selected="tab === id" @click="show(id)">{{ name }}</button>
      </nav>
      <p v-if="notice" class="ac-ok" role="status">{{ notice }}</p>
      <p v-if="error" class="ac-error" role="alert">{{ error }}</p>
      <div v-if="account" class="ac-body">
        <p v-if="account.deleteAfter" class="ac-warn">账号将于 {{ when(account.deleteAfter) }} 注销，可在网页或小程序“账号与安全”中撤销。</p>

        <template v-if="tab === 'profile'">
          <label>昵称<input v-model="nickname" maxlength="20" :placeholder="account.username" /></label>
          <label>性别<select v-model="gender"><option v-for="(name, key) in GENDER" :key="key" :value="key">{{ name }}</option></select></label>
          <label>个人简介<textarea v-model="bio" maxlength="120" rows="3" placeholder="介绍一下自己，最多 120 字"></textarea></label>
          <small class="ac-hint">头像请在网页或小程序中更换。</small>
          <button class="primary" :disabled="busy" @click="saveProfile">保存资料</button>
        </template>

        <template v-if="tab === 'security'">
          <h3>修改密码</h3>
          <template v-if="account.passwordSet">
            <input v-model="current" type="password" placeholder="当前密码" />
            <input v-model="newPassword" type="password" maxlength="64" placeholder="新密码：8～64 位，字母、数字、符号至少两种" />
            <input v-model="repeat" type="password" maxlength="64" placeholder="再次输入新密码" />
            <button class="primary" :disabled="busy" @click="savePassword">保存新密码</button>
          </template>
          <small v-else class="ac-hint">该账号还没有登录密码，请先在微信小程序“账号与安全”中设置。</small>
          <div class="ac-title"><h3>登录设备</h3>
            <button v-if="devices.length > 1" class="ghost" :disabled="busy" @click="signOutOthers">退出其他设备</button></div>
          <div v-for="d in devices" :key="d.sid" class="ac-row">
            <div><b>{{ d.name }}</b><small>{{ when(d.loginTime) }}{{ d.method ? ' · ' + METHOD[d.method] : '' }}{{ d.network ? ' · ' + d.network : '' }}</small></div>
            <small v-if="d.current">当前设备</small>
            <button v-else class="ac-link" :disabled="busy" @click="removeDevice(d)">移除</button>
          </div>
          <h3>登录记录</h3>
          <div v-for="e in logins" :key="e.id" class="ac-row">
            <div><b>{{ e.device }}</b><small>{{ when(e.at) }} · {{ METHOD[e.method] }}{{ e.network ? ' · ' + e.network : '' }}</small></div>
            <span class="ac-tag" :class="tone(e)">{{ outcome(e) }}</span>
          </div>
          <button v-if="nextBefore" class="ac-link" :disabled="busy" @click="more">查看更早的记录</button>
          <small class="ac-hint">邮箱、微信绑定和注销账号请在网页或小程序中操作。</small>
        </template>

        <template v-if="tab === 'privacy'">
          <label>谁能看我的主页<select :value="account.privacy.profileVisibility"
            @change="savePrivacy({ profileVisibility: ($event.target as HTMLSelectElement).value as Privacy['profileVisibility'] })">
            <option v-for="(name, key) in VISIBILITY" :key="key" :value="key">{{ name }}</option></select></label>
          <label class="ac-switch"><input type="checkbox" :checked="account.privacy.showListings"
            @change="savePrivacy({ showListings: ($event.target as HTMLInputElement).checked })" />主页展示我在售的商品</label>
          <label class="ac-switch"><input type="checkbox" :checked="account.privacy.showGender"
            @change="savePrivacy({ showGender: ($event.target as HTMLInputElement).checked })" />主页展示性别</label>
          <label class="ac-switch"><input type="checkbox" :checked="account.privacy.loginAlertEmail"
            @change="savePrivacy({ loginAlertEmail: ($event.target as HTMLInputElement).checked })" />异常登录时发邮件提醒</label>
          <h3>黑名单</h3>
          <div v-for="b in blocks" :key="b.userId" class="ac-row">
            <div><b>{{ b.name }}</b><small>{{ when(b.blockedAt) }} 拉黑</small></div>
            <button class="ac-link" :disabled="busy" @click="unblock(b)">移出</button>
          </div>
          <small v-if="!blocks.length" class="ac-hint">黑名单是空的。</small>
        </template>
      </div>
    </section>
  </div>
</template>
