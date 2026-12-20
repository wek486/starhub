<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ArrowLeft, Monitor, ShieldCheck, UserRound, EyeOff, LogOut } from 'lucide-vue-next'
import { api, failure, logout, patchProfile } from './auth'
import Avatar from './Avatar.vue'
import {
  FAILURE, GENDER, METHOD, RISK, VISIBILITY, displayName, passwordProblem, when,
  type Account, type Blocked, type Device, type Gender, type LoginEntry, type Privacy,
} from './account'

// V0.24 web account center: #account (profile), #account/security, #account/privacy. Same server
// endpoints and wording as the mini program's pages/account/*. WeChat codes only exist inside the
// mini program, so an account without a password is sent there for proof of identity.
const props = defineProps<{ route: string }>()
const tab = computed(() => (props.route.split('/')[1] ?? '') as '' | 'security' | 'privacy')
const tabs = [
  { id: '', name: '个人资料', icon: UserRound },
  { id: 'security', name: '账号与安全', icon: ShieldCheck },
  { id: 'privacy', name: '隐私与黑名单', icon: EyeOff },
] as const

const account = ref<Account>()
const loadError = ref('')
const busy = ref(false)
const error = ref('')
const notice = ref('')

// profile form
const nickname = ref(''), bio = ref(''), gender = ref<Gender>('UNKNOWN'), avatar = ref<string | null>(null)
const uploading = ref(false)
// security
type Panel = '' | 'password' | 'email' | 'email-remove' | 'wechat-unbind' | 'delete'
const panel = ref<Panel>('')
const current = ref(''), newName = ref(''), newPassword = ref(''), repeat = ref('')
const email = ref(''), code = ref(''), codeSent = ref(''), confirmText = ref('')
const blockers = ref<string[]>([])
const devices = ref<Device[]>([])
const logins = ref<LoginEntry[]>([])
const nextBefore = ref<string | null>(null)
// privacy
const blocks = ref<Blocked[]>([])

const noPassword = computed(() => account.value && !account.value.passwordSet)

function fill(a: Account) {
  account.value = a
  nickname.value = a.nickname
  bio.value = a.bio
  gender.value = a.gender
  avatar.value = a.avatar
  patchProfile({ username: a.username, nickname: a.nickname, avatar: a.avatar, deleteAfter: a.deleteAfter })
}

async function load() {
  loadError.value = ''
  try {
    const [a, d, h, b] = await Promise.all([
      api<Account>('/me/account'),
      api<Device[]>('/me/sessions'),
      api<{ items: LoginEntry[]; nextBefore: string | null }>('/me/logins?limit=10'),
      api<Blocked[]>('/me/blocks'),
    ])
    fill(a)
    devices.value = d
    logins.value = h.items
    nextBefore.value = h.nextBefore
    blocks.value = b
  } catch (e) {
    loadError.value = failure(e, '个人中心加载失败，请稍后重试')
  }
}
onMounted(load)
watch(tab, () => {
  panel.value = ''
  error.value = notice.value = ''
})

async function run(job: () => Promise<string | void>) {
  if (busy.value) return
  busy.value = true
  error.value = notice.value = ''
  try {
    notice.value = (await job()) || ''
  } catch (e) {
    error.value = e instanceof Error && !('status' in e) ? e.message : failure(e)
  } finally {
    busy.value = false
  }
}
const post = <T,>(path: string, body: object, method = 'POST') =>
  api<T>(path, { method, body: JSON.stringify(body) })

// ---- profile
async function pickAvatar(event: Event) {
  const file = (event.target as HTMLInputElement).files?.[0]
  ;(event.target as HTMLInputElement).value = ''
  if (!file || uploading.value) return
  if (!["image/png", "image/jpeg"].includes(file.type) || file.size > 5 * 1024 * 1024) return (error.value = '请选择不超过 5 MiB 的 JPEG 或 PNG 图片')
  uploading.value = true
  error.value = ''
  try {
    const body = new FormData()
    body.append('file', file)
    avatar.value = (await api<{ id: string }>('/media', { method: 'POST', body })).id
  } catch (e) {
    error.value = failure(e, '头像上传失败')
  } finally {
    uploading.value = false
  }
}
const saveProfile = () =>
  run(async () => {
    if ([...nickname.value.trim()].length > 20) throw Error('昵称最多 20 字')
    if ([...bio.value.trim()].length > 120) throw Error('个人简介最多 120 字')
    fill(await post<Account>('/me/profile', { nickname: nickname.value, bio: bio.value, gender: gender.value, avatarId: avatar.value }, 'PUT'))
    return '资料已保存'
  })

// ---- security
function open(p: Panel) {
  panel.value = panel.value === p ? '' : p
  error.value = notice.value = ''
  current.value = newPassword.value = repeat.value = newName.value = email.value = code.value = confirmText.value = codeSent.value = ''
  if (p === 'delete')
    api<{ blockers: string[] }>('/me/deletion').then((r) => (blockers.value = r.blockers)).catch(() => (blockers.value = []))
}
function proof() {
  if (noPassword.value) throw Error('该账号还没有登录密码，请先在微信小程序“账号与安全”中设置')
  if (!current.value) throw Error('请输入当前登录密码')
  return { password: current.value }
}
const savePassword = () =>
  run(async () => {
    const a = account.value!
    const name = a.usernameEditable && newName.value.trim() ? newName.value.trim() : a.username
    const problem = passwordProblem(newPassword.value, name)
    if (problem) throw Error(problem)
    if (newPassword.value !== repeat.value) throw Error('两次输入的新密码不一致')
    fill(await post<Account>('/me/password', { current: proof().password, password: newPassword.value, username: null }))
    panel.value = ''
    devices.value = await api<Device[]>('/me/sessions')
    return '密码已修改，其他设备已退出登录'
  })
const sendCode = () =>
  run(async () => {
    if (!email.value.trim()) throw Error('请输入邮箱')
    codeSent.value = (await post<{ sentTo: string }>('/me/email/code', { email: email.value.trim(), ...proof() })).sentTo
  })
const verifyCode = () =>
  run(async () => {
    if (!/^\d{6}$/.test(code.value)) throw Error('请输入 6 位验证码')
    fill(await post<Account>('/me/email/verify', { code: code.value }))
    panel.value = ''
    return '邮箱已绑定，可用于找回密码'
  })
const removeEmail = () =>
  run(async () => {
    fill(await post<Account>('/me/email/remove', proof()))
    panel.value = ''
    return '已解绑邮箱'
  })
const unbindWechat = () =>
  run(async () => {
    fill(await post<Account>('/me/wechat/unbind', proof()))
    panel.value = ''
    return '已解绑微信'
  })
const requestDeletion = () =>
  run(async () => {
    if (confirmText.value !== '注销') throw Error('请输入“注销”两个字确认')
    fill(await post<Account>('/me/deletion', { ...proof(), confirm: '注销' }))
    panel.value = ''
    devices.value = await api<Device[]>('/me/sessions')
    return '已提交注销申请，7 天内可撤销'
  })
const cancelDeletion = () =>
  run(async () => {
    fill(await post<Account>('/me/deletion/cancel', {}))
    return '已撤销注销'
  })
const removeDevice = (d: Device) =>
  run(async () => {
    if (!confirm('“' + d.name + '”将立即退出登录。')) return
    await api('/me/sessions/' + d.sid, { method: 'DELETE' })
    devices.value = devices.value.filter((x) => x.sid !== d.sid)
    return '已移除设备'
  })
const signOutOthers = () =>
  run(async () => {
    if (!confirm('除当前设备外，所有设备将立即退出登录。')) return
    const r = await post<{ ended: number }>('/me/sessions/revoke-others', {})
    devices.value = devices.value.filter((d) => d.current)
    return r.ended ? '已退出 ' + r.ended + ' 台设备' : '没有其他设备'
  })
const more = () =>
  run(async () => {
    const h = await api<{ items: LoginEntry[]; nextBefore: string | null }>('/me/logins?limit=10&before=' + nextBefore.value)
    logins.value.push(...h.items)
    nextBefore.value = h.nextBefore
  })
const outcome = (e: LoginEntry) => (e.success ? RISK[e.risk] || '登录成功' : FAILURE[e.reason] || '登录失败')
const tone = (e: LoginEntry) => (!e.success ? 'bad' : e.risk === 'UNUSUAL' ? 'warn' : e.risk ? 'new' : '')

// ---- privacy
async function savePrivacy(change: Partial<Privacy>) {
  if (!account.value || busy.value) return
  const before = account.value.privacy
  account.value.privacy = { ...before, ...change }
  await run(async () => {
    try {
      account.value!.privacy = (await post<Account>('/me/privacy', account.value!.privacy, 'PUT')).privacy
    } catch (e) {
      account.value!.privacy = before
      throw e
    }
  })
}
const unblock = (b: Blocked) =>
  run(async () => {
    blocks.value = await api<Blocked[]>('/me/blocks/' + b.userId, { method: 'DELETE' })
    return '已将 ' + b.name + ' 移出黑名单'
  })
</script>

<template>
  <main class="wrap account-center">
    <a class="back" href="#"><ArrowLeft :size="20" />返回市集</a>
    <div class="ac-head" v-if="account">
      <Avatar :id="account.avatar" :name="displayName(account)" :size="64" />
      <div>
        <h1>{{ displayName(account) }}</h1>
        <small>星集号 {{ account.username }} · {{ account.campusName }}</small>
      </div>
      <a :href="'#user/' + account.id" data-test="my-homepage">查看我的主页</a>
    </div>
    <nav class="ac-tabs" role="tablist" aria-label="个人中心">
      <a v-for="t in tabs" :key="t.id" role="tab" :href="'#account' + (t.id ? '/' + t.id : '')"
        :aria-selected="tab === t.id"><component :is="t.icon" :size="17" />{{ t.name }}</a>
    </nav>
    <p v-if="loadError" role="alert" class="ac-error">{{ loadError }} <button @click="load">重试</button></p>
    <p v-if="notice" class="ac-ok" role="status" data-test="account-notice">{{ notice }}</p>
    <p v-if="error" class="ac-error" role="alert" data-test="account-error">{{ error }}</p>

    <template v-if="account">
      <section v-if="account.deleteAfter" class="ac-card warn" data-test="deletion-pending">
        <h2>账号将于 {{ when(account.deleteAfter) }} 注销</h2>
        <p>到期后资料、邮箱和微信绑定将被永久清除，此前可随时撤销。</p>
        <button class="primary" :disabled="busy" data-test="cancel-deletion" @click="cancelDeletion">撤销注销，继续使用</button>
      </section>

      <!-- profile -->
      <section v-if="tab === ''" class="ac-card">
        <h2>个人资料</h2>
        <div class="ac-avatar">
          <Avatar :id="avatar" :name="nickname || account.username" :size="72" />
          <label class="ac-link">{{ uploading ? '正在上传…' : '更换头像' }}
            <input type="file" accept="image/jpeg,image/png" hidden :disabled="uploading" @change="pickAvatar" /></label>
          <button v-if="avatar" class="ac-link" @click="avatar = null">使用默认头像</button>
        </div>
        <label>昵称<input v-model="nickname" maxlength="20" :placeholder="account.username" data-test="nickname" /></label>
        <label>性别<select v-model="gender" data-test="gender">
          <option v-for="(name, key) in GENDER" :key="key" :value="key">{{ name }}</option>
        </select></label>
        <label>个人简介<textarea v-model="bio" maxlength="120" rows="3" placeholder="介绍一下自己，最多 120 字" data-test="bio"></textarea>
          <small>{{ [...bio].length }}/120</small></label>
        <button class="primary" :disabled="busy || uploading" data-test="save-profile" @click="saveProfile">{{ busy ? '正在保存…' : '保存资料' }}</button>
      </section>

      <!-- security -->
      <template v-if="tab === 'security'">
        <section class="ac-card">
          <h2>登录方式</h2>
          <p>所有方式都登录同一个星集账号，建议至少保留两种，微信不能用时仍能找回账号。</p>
          <div class="ac-row">
            <div><b>账号与密码</b><small>{{ account.username }} · {{ account.passwordSet ? '已设置密码' : '未设置密码' }}</small></div>
            <button v-if="account.passwordSet" class="ac-link" data-test="open-password" @click="open('password')">{{ panel === 'password' ? '收起' : '修改密码' }}</button>
            <small v-else>请在微信小程序中设置</small>
          </div>
          <div v-if="panel === 'password'" class="ac-panel">
            <input v-model="current" type="password" autocomplete="current-password" placeholder="当前密码" data-test="current-password" />
            <input v-model="newPassword" type="password" autocomplete="new-password" maxlength="64" placeholder="新密码：8～64 位，字母、数字、符号至少两种" data-test="new-password" />
            <input v-model="repeat" type="password" autocomplete="new-password" maxlength="64" placeholder="再次输入新密码" data-test="repeat-password" />
            <button class="primary" :disabled="busy" data-test="save-password" @click="savePassword">保存新密码</button>
          </div>
          <div class="ac-row">
            <div><b>微信</b><small>{{ account.wechat.bound ? '已绑定' + (account.wechat.boundAt ? ' · ' + when(account.wechat.boundAt) : '') : account.wechat.configured ? '未绑定，可在微信小程序中绑定' : '微信登录未开通' }}</small></div>
            <button v-if="account.wechat.bound" class="ac-link danger" @click="open('wechat-unbind')">解绑</button>
          </div>
          <div v-if="panel === 'wechat-unbind'" class="ac-panel">
            <p v-if="noPassword">请先设置登录密码，否则解绑后将无法登录。</p>
            <template v-else>
              <p>解绑后该微信不能再登录此账号，请使用账号密码登录。</p>
              <input v-model="current" type="password" placeholder="当前登录密码" />
              <button class="danger-btn" :disabled="busy" @click="unbindWechat">确认解绑</button>
            </template>
          </div>
          <div class="ac-row">
            <div><b>邮箱</b><small>{{ account.email ? account.email.address : account.mailConfigured ? '未绑定，绑定后可找回密码' : '邮件服务未开通' }}</small></div>
            <span>
              <button v-if="account.mailConfigured" class="ac-link" data-test="open-email" @click="open('email')">{{ account.email ? '更换' : '绑定' }}</button>
              <button v-if="account.email" class="ac-link danger" @click="open('email-remove')">解绑</button>
            </span>
          </div>
          <div v-if="panel === 'email'" class="ac-panel">
            <template v-if="!codeSent">
              <input v-model="email" type="email" placeholder="name@example.com" data-test="email" />
              <input v-model="current" type="password" placeholder="当前登录密码" data-test="email-password" />
              <button class="primary" :disabled="busy" data-test="send-email-code" @click="sendCode">{{ busy ? '正在发送…' : '发送验证码' }}</button>
            </template>
            <template v-else>
              <p>验证码已发到 {{ codeSent }}，10 分钟内有效。</p>
              <input v-model="code" inputmode="numeric" maxlength="6" placeholder="6 位验证码" data-test="email-code" />
              <button class="primary" :disabled="busy" data-test="verify-email" @click="verifyCode">确认绑定</button>
            </template>
          </div>
          <div v-if="panel === 'email-remove'" class="ac-panel">
            <p>解绑后不能再用这个邮箱找回密码。</p>
            <input v-model="current" type="password" placeholder="当前登录密码" />
            <button class="danger-btn" :disabled="busy" @click="removeEmail">确认解绑</button>
          </div>
        </section>

        <section class="ac-card">
          <div class="ac-title"><h2>登录设备</h2>
            <button v-if="devices.length > 1" class="ac-link" :disabled="busy" data-test="revoke-others" @click="signOutOthers">退出其他设备</button></div>
          <div class="device" v-for="d in devices" :key="d.sid" data-test="device">
            <Monitor :size="21" />
            <div>{{ d.name }}<small>{{ when(d.loginTime) }}{{ d.method ? ' · ' + METHOD[d.method] : '' }}{{ d.network ? ' · ' + d.network : '' }}</small></div>
            <small v-if="d.current">当前设备</small>
            <button v-else :disabled="busy" data-test="device-remove" @click="removeDevice(d)">移除</button>
          </div>
          <button class="leave" :disabled="busy" @click="logout()"><LogOut :size="17" />退出当前设备</button>
        </section>

        <section class="ac-card">
          <h2>登录记录</h2>
          <p>网络只显示前两段。看到不认识的“异常登录”，请立即修改密码。</p>
          <div class="ac-row" v-for="e in logins" :key="e.id" data-test="login-entry">
            <div><b>{{ e.device }}</b><small>{{ when(e.at) }} · {{ METHOD[e.method] }}{{ e.network ? ' · ' + e.network : '' }}</small></div>
            <span class="ac-tag" :class="tone(e)">{{ outcome(e) }}</span>
          </div>
          <p v-if="!logins.length">暂无记录</p>
          <button v-if="nextBefore" class="ac-link" :disabled="busy" @click="more">查看更早的记录</button>
        </section>

        <section v-if="!account.deleteAfter" class="ac-card">
          <div class="ac-title"><h2>注销账号</h2>
            <button class="ac-link danger" data-test="open-delete" @click="open('delete')">{{ panel === 'delete' ? '收起' : '申请注销' }}</button></div>
          <div v-if="panel === 'delete'" class="ac-panel">
            <p>提交后有 7 天冷静期，期间可撤销。到期后昵称、头像、邮箱、微信绑定和登录记录将被永久清除，账号名释放，交易记录匿名保留。</p>
            <ul v-if="blockers.length" class="ac-blockers"><li v-for="b in blockers" :key="b">{{ b }}</li></ul>
            <template v-else>
              <input v-model="current" type="password" placeholder="当前登录密码" />
              <input v-model="confirmText" placeholder="输入“注销”两个字确认" data-test="delete-confirm" />
              <button class="danger-btn" :disabled="busy" data-test="confirm-delete" @click="requestDeletion">提交注销申请</button>
            </template>
          </div>
        </section>
      </template>

      <!-- privacy -->
      <template v-if="tab === 'privacy'">
        <section class="ac-card">
          <h2>隐私设置</h2>
          <p>修改后立即生效。</p>
          <label>谁能看我的主页<select :value="account.privacy.profileVisibility" data-test="visibility"
            @change="savePrivacy({ profileVisibility: ($event.target as HTMLSelectElement).value as Privacy['profileVisibility'] })">
            <option v-for="(name, key) in VISIBILITY" :key="key" :value="key">{{ name }}</option>
          </select></label>
          <label class="ac-switch"><input type="checkbox" :checked="account.privacy.showListings"
            @change="savePrivacy({ showListings: ($event.target as HTMLInputElement).checked })" />主页展示我在售的商品</label>
          <label class="ac-switch"><input type="checkbox" :checked="account.privacy.showGender"
            @change="savePrivacy({ showGender: ($event.target as HTMLInputElement).checked })" />主页展示性别</label>
          <label class="ac-switch"><input type="checkbox" :checked="account.privacy.loginAlertEmail"
            @change="savePrivacy({ loginAlertEmail: ($event.target as HTMLInputElement).checked })" />异常登录时发邮件提醒（需绑定邮箱）</label>
        </section>
        <section class="ac-card">
          <h2>黑名单</h2>
          <p>黑名单里的同学不能和你发起会话或发消息，也看不到你的主页。</p>
          <div class="ac-row" v-for="b in blocks" :key="b.userId" data-test="blocked">
            <a class="ac-who" :href="'#user/' + b.userId"><Avatar :id="b.avatar" :name="b.name" :size="34" />
              <span><b>{{ b.name }}</b><small>{{ when(b.blockedAt) }} 拉黑</small></span></a>
            <button class="ac-link" :disabled="busy" @click="unblock(b)">移出</button>
          </div>
          <p v-if="!blocks.length">黑名单是空的</p>
        </section>
      </template>
    </template>
  </main>
</template>
