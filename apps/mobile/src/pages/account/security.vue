<script setup lang="ts">
import { computed, ref } from 'vue'
import { onShow, onPullDownRefresh } from '@dcloudio/uni-app'
import { api, restore, session, wechatCode, bindWechat, patchProfile, logout } from '../../api'
import { toast } from '../../format'
import { METHOD, FAILURE, RISK, passwordProblem, when, type Account, type Device, type LoginEntry } from '../../account'

// V0.24 account and security: sign-in methods (password, WeChat, email), devices, sign-in history, deletion.
type Panel = '' | 'password' | 'email' | 'email-remove' | 'wechat-bind' | 'wechat-unbind' | 'delete'
const account = ref<Account>()
const devices = ref<Device[]>([])
const logins = ref<LoginEntry[]>([])
const nextBefore = ref<string | null>(null)
const panel = ref<Panel>('')
const busy = ref(false)
const error = ref('')
const loadError = ref('')
// form fields
const current = ref('')
const newName = ref('')
const newPassword = ref('')
const repeat = ref('')
const email = ref('')
const code = ref('')
const codeSent = ref('')
const confirmText = ref('')
const blockers = ref<string[]>([])
const replace = ref(false)
const inMiniProgram = process.env.UNI_PLATFORM === 'mp-weixin'

const proofHint = computed(() => account.value?.passwordSet ? '' : inMiniProgram ? '将使用当前微信确认身份' : '该账号还没有密码，请在微信小程序中操作')

async function load() {
  loadError.value = ''
  try {
    const [a, d, h] = await Promise.all([
      api<Account>('/me/account'),
      api<Device[]>('/me/sessions'),
      api<{ items: LoginEntry[]; nextBefore: string | null }>('/me/logins?limit=10'),
    ])
    account.value = a
    devices.value = d
    logins.value = h.items
    nextBefore.value = h.nextBefore
    patchProfile({ username: a.username, deleteAfter: a.deleteAfter })
  } catch (e) {
    loadError.value = (e as Error).message
  }
}
onShow(async () => {
  await restore()
  if (!session.profile) return uni.redirectTo({ url: '/pages/login/index' })
  await load()
})
onPullDownRefresh(async () => {
  await load()
  uni.stopPullDownRefresh()
})

function open(p: Panel) {
  panel.value = panel.value === p ? '' : p
  error.value = ''
  current.value = newPassword.value = repeat.value = newName.value = email.value = code.value = confirmText.value = ''
  codeSent.value = ''
  replace.value = p === 'wechat-bind' && !!account.value?.wechat.bound
  if (p === 'delete') api<{ blockers: string[] }>('/me/deletion').then((r) => (blockers.value = r.blockers)).catch(() => (blockers.value = []))
}

/** Proof of identity: the current password, or a fresh code of the bound WeChat. */
async function proof(): Promise<{ password?: string; wechatCode?: string }> {
  if (account.value?.passwordSet) {
    if (!current.value) throw new Error('请输入当前登录密码')
    return { password: current.value }
  }
  if (!inMiniProgram) throw new Error('该账号还没有密码，请在微信小程序中操作')
  return { wechatCode: await wechatCode() }
}

async function run(job: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    await job()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}

const savePassword = () => run(async () => {
  const a = account.value!
  const name = a.usernameEditable && newName.value.trim() ? newName.value.trim() : a.username
  const problem = passwordProblem(newPassword.value, name)
  if (problem) throw new Error(problem)
  if (newPassword.value !== repeat.value) throw new Error('两次输入的新密码不一致')
  const p = await proof()
  account.value = await api<Account>('/me/password', {
    body: { current: p.password, wechatCode: p.wechatCode, password: newPassword.value, username: a.usernameEditable ? newName.value.trim() || null : null },
  })
  patchProfile({ username: account.value.username })
  panel.value = ''
  toast(a.passwordSet ? '密码已修改，其他设备已退出' : '已设置登录密码')
  devices.value = await api<Device[]>('/me/sessions')
})

const sendCode = () => run(async () => {
  if (!email.value.trim()) throw new Error('请输入邮箱')
  const p = await proof()
  const r = await api<{ sentTo: string }>('/me/email/code', { body: { email: email.value.trim(), ...p } })
  codeSent.value = r.sentTo
  toast('验证码已发送')
})
const verifyCode = () => run(async () => {
  if (!/^\d{6}$/.test(code.value)) throw new Error('请输入 6 位验证码')
  account.value = await api<Account>('/me/email/verify', { body: { code: code.value } })
  panel.value = ''
  toast('邮箱已绑定')
})
const removeEmail = () => run(async () => {
  account.value = await api<Account>('/me/email/remove', { body: await proof() })
  panel.value = ''
  toast('已解绑邮箱')
})
const bind = () => run(async () => {
  if (!current.value) throw new Error('请输入星集账号密码')
  await bindWechat(current.value, replace.value)
  panel.value = ''
  toast(replace.value ? '已换绑到当前微信' : '已绑定当前微信')
  await load()
})
const unbind = () => run(async () => {
  if (!current.value) throw new Error('请输入登录密码')
  account.value = await api<Account>('/me/wechat/unbind', { body: { password: current.value } })
  panel.value = ''
  toast('已解绑微信')
})
const requestDeletion = () => run(async () => {
  if (confirmText.value !== '注销') throw new Error('请输入“注销”两个字确认')
  const p = await proof()
  account.value = await api<Account>('/me/deletion', { body: { ...p, confirm: '注销' } })
  patchProfile({ deleteAfter: account.value.deleteAfter })
  panel.value = ''
  toast('已提交注销申请')
  devices.value = await api<Device[]>('/me/sessions')
})
const cancelDeletion = () => run(async () => {
  account.value = await api<Account>('/me/deletion/cancel', { body: {} })
  patchProfile({ deleteAfter: null })
  toast('已撤销注销')
})

async function remove(d: Device) {
  const ok = await new Promise<boolean>((resolve) =>
    uni.showModal({ title: '移除设备', content: '“' + d.name + '”将立即退出登录。', success: (r) => resolve(r.confirm) }),
  )
  if (!ok) return
  try {
    await api('/me/sessions/' + d.sid, { method: 'DELETE' })
    devices.value = devices.value.filter((x) => x.sid !== d.sid)
    toast('已移除')
  } catch (e) {
    toast((e as Error).message)
  }
}
async function signOutOthers() {
  const ok = await new Promise<boolean>((resolve) =>
    uni.showModal({ title: '退出其他设备', content: '除当前设备外，所有设备将立即退出登录。', success: (r) => resolve(r.confirm) }),
  )
  if (!ok) return
  try {
    const r = await api<{ ended: number }>('/me/sessions/revoke-others', { body: {} })
    devices.value = devices.value.filter((d) => d.current)
    toast(r.ended ? '已退出 ' + r.ended + ' 台设备' : '没有其他设备')
  } catch (e) {
    toast((e as Error).message)
  }
}
async function more() {
  if (!nextBefore.value) return
  try {
    const h = await api<{ items: LoginEntry[]; nextBefore: string | null }>('/me/logins?limit=10&before=' + nextBefore.value)
    logins.value.push(...h.items)
    nextBefore.value = h.nextBefore
  } catch (e) {
    toast((e as Error).message)
  }
}
const outcome = (e: LoginEntry) => (e.success ? RISK[e.risk] || '登录成功' : FAILURE[e.reason] || '登录失败')
async function leave() {
  await logout()
  uni.switchTab({ url: '/pages/market/index' })
}
</script>

<template>
  <view class="wrap">
    <view v-if="loadError" class="card"><text class="error">{{ loadError }}</text><button class="btn ghost block" @click="load">重试</button></view>
    <template v-if="account">
      <view v-if="account.deleteAfter" class="card warn" data-test="deletion-pending">
        <text class="title small block-tight">账号将于 {{ when(account.deleteAfter) }} 注销</text>
        <text class="muted block">到期后资料、邮箱和微信绑定将被永久清除，此前可随时撤销。</text>
        <button class="btn block" :disabled="busy" data-test="cancel-deletion" @click="cancelDeletion">撤销注销，继续使用</button>
      </view>

      <view class="card">
        <text class="title">登录方式</text>
        <text class="muted block">所有方式都登录同一个星集账号。至少保留两种，微信不能用时仍能找回账号。</text>

        <view class="item between">
          <view class="grow">
            <text class="block-tight">账号与密码</text>
            <text class="muted">{{ account.username }} · {{ account.passwordSet ? '已设置密码' : '未设置密码' }}</text>
          </view>
          <text class="link" data-test="open-password" @click="open('password')">{{ panel === 'password' ? '收起' : account.passwordSet ? '修改密码' : '设置' }}</text>
        </view>
        <view v-if="panel === 'password'" class="panel">
          <template v-if="account.usernameEditable">
            <text class="muted block-tight">可以把自动生成的账号 {{ account.username }} 改成好记的名字，只能改这一次。</text>
            <input v-model="newName" class="input block" maxlength="32" placeholder="新账号名（选填）：字母开头，4～32 位" data-test="new-username" />
          </template>
          <input v-if="account.passwordSet" v-model="current" class="input block" password placeholder="当前密码" data-test="current-password" />
          <input v-model="newPassword" class="input block" password maxlength="64" placeholder="新密码：8～64 位，字母、数字、符号至少两种" data-test="new-password" />
          <input v-model="repeat" class="input block" password maxlength="64" placeholder="再次输入新密码" data-test="repeat-password" />
          <text v-if="proofHint" class="muted block">{{ proofHint }}</text>
          <button class="btn block" :disabled="busy" data-test="save-password" @click="savePassword">{{ busy ? '正在保存…' : '保存' }}</button>
        </view>

        <view class="item between">
          <view class="grow">
            <text class="block-tight">微信</text>
            <text class="muted">{{ account.wechat.bound ? '已绑定' + (account.wechat.boundAt ? ' · ' + when(account.wechat.boundAt) : '') : account.wechat.configured ? '未绑定' : '微信登录未开通' }}</text>
          </view>
          <view class="actions">
            <text v-if="inMiniProgram && account.wechat.configured" class="link" data-test="open-wechat-bind" @click="open('wechat-bind')">{{ account.wechat.bound ? '换绑当前微信' : '绑定当前微信' }}</text>
            <text v-if="account.wechat.bound" class="link danger" data-test="open-wechat-unbind" @click="open('wechat-unbind')">解绑</text>
          </view>
        </view>
        <view v-if="panel === 'wechat-bind'" class="panel">
          <text class="muted block-tight">{{ account.wechat.bound ? '换绑后原来的微信不能再登录此账号。' : '绑定后当前微信可以直接登录 ' + account.username + '。' }}请输入星集密码确认。</text>
          <input v-model="current" class="input block" password placeholder="星集账号密码" />
          <button class="btn block" :disabled="busy" @click="bind">{{ busy ? '正在处理…' : account.wechat.bound ? '确认换绑' : '确认绑定' }}</button>
        </view>
        <view v-if="panel === 'wechat-unbind'" class="panel">
          <text v-if="!account.passwordSet" class="muted block-tight">请先设置登录密码，否则解绑后将无法登录。</text>
          <template v-else>
            <text class="muted block-tight">解绑后该微信不能再登录此账号，请使用账号密码登录。</text>
            <input v-model="current" class="input block" password placeholder="当前登录密码" data-test="unbind-password" />
            <button class="btn danger block" :disabled="busy" data-test="confirm-unbind" @click="unbind">确认解绑</button>
          </template>
        </view>

        <view class="item between">
          <view class="grow">
            <text class="block-tight">邮箱</text>
            <text class="muted">{{ account.email ? account.email.address : account.mailConfigured ? '未绑定，绑定后可找回密码' : '邮件服务未开通' }}</text>
          </view>
          <view class="actions">
            <text v-if="account.mailConfigured" class="link" data-test="open-email" @click="open('email')">{{ account.email ? '更换' : '绑定' }}</text>
            <text v-if="account.email" class="link danger" @click="open('email-remove')">解绑</text>
          </view>
        </view>
        <view v-if="panel === 'email'" class="panel">
          <template v-if="!codeSent">
            <input v-model="email" class="input block" placeholder="name@example.com" data-test="email" />
            <input v-if="account.passwordSet" v-model="current" class="input block" password placeholder="当前登录密码" data-test="email-password" />
            <text v-if="proofHint" class="muted block">{{ proofHint }}</text>
            <button class="btn block" :disabled="busy" data-test="send-email-code" @click="sendCode">{{ busy ? '正在发送…' : '发送验证码' }}</button>
          </template>
          <template v-else>
            <text class="muted block-tight">验证码已发到 {{ codeSent }}，10 分钟内有效。</text>
            <input v-model="code" class="input block" type="number" maxlength="6" placeholder="6 位验证码" data-test="email-code" />
            <button class="btn block" :disabled="busy" data-test="verify-email" @click="verifyCode">确认绑定</button>
          </template>
        </view>
        <view v-if="panel === 'email-remove'" class="panel">
          <text class="muted block-tight">解绑后不能再用这个邮箱找回密码。</text>
          <input v-if="account.passwordSet" v-model="current" class="input block" password placeholder="当前登录密码" />
          <text v-if="proofHint" class="muted block">{{ proofHint }}</text>
          <button class="btn danger block" :disabled="busy" @click="removeEmail">确认解绑</button>
        </view>
        <text v-if="error && panel" class="error block" data-test="security-error">{{ error }}</text>
      </view>

      <view class="card">
        <view class="between">
          <text class="title">登录设备</text>
          <text v-if="devices.length > 1" class="link" data-test="revoke-others" @click="signOutOthers">退出其他设备</text>
        </view>
        <view v-for="d in devices" :key="d.sid" class="device between" data-test="device">
          <view class="grow">
            <text class="block-tight">{{ d.name }}</text>
            <text class="muted small-text">{{ when(d.loginTime) }}{{ d.method ? ' · ' + METHOD[d.method] : '' }}{{ d.network ? ' · ' + d.network : '' }}</text>
          </view>
          <text v-if="d.current" class="muted small-text">当前设备</text>
          <text v-else class="link" data-test="device-remove" @click="remove(d)">移除</text>
        </view>
      </view>

      <view class="card">
        <text class="title">登录记录</text>
        <text class="muted block">网络只显示前两段。看到不认识的“异常登录”，请立即修改密码。</text>
        <view v-for="e in logins" :key="e.id" class="device between" data-test="login-entry">
          <view class="grow">
            <text class="block-tight">{{ e.device }}</text>
            <text class="muted small-text">{{ when(e.at) }} · {{ METHOD[e.method] }}{{ e.network ? ' · ' + e.network : '' }}</text>
          </view>
          <text :class="['tag', !e.success ? 'red' : e.risk === 'UNUSUAL' ? 'amber' : e.risk ? 'blue' : 'gray']">{{ outcome(e) }}</text>
        </view>
        <view v-if="!logins.length" class="muted block">暂无记录</view>
        <text v-if="nextBefore" class="link block center" @click="more">查看更早的记录</text>
      </view>

      <view v-if="!account.deleteAfter" class="card">
        <view class="between">
          <text class="title small">注销账号</text>
          <text class="link danger" data-test="open-delete" @click="open('delete')">{{ panel === 'delete' ? '收起' : '申请注销' }}</text>
        </view>
        <view v-if="panel === 'delete'" class="panel">
          <text class="muted block-tight">提交后有 7 天冷静期，期间登录可撤销。到期后昵称、头像、邮箱、微信绑定和登录记录将被永久清除，账号名释放，交易记录匿名保留。</text>
          <view v-if="blockers.length" class="notice-bar block">
            <text v-for="b in blockers" :key="b" class="block-tight">· {{ b }}</text>
          </view>
          <template v-else>
            <input v-if="account.passwordSet" v-model="current" class="input block" password placeholder="当前登录密码" />
            <text v-if="proofHint" class="muted block">{{ proofHint }}</text>
            <input v-model="confirmText" class="input block" placeholder="输入“注销”两个字确认" data-test="delete-confirm" />
            <button class="btn danger block" :disabled="busy" data-test="confirm-delete" @click="requestDeletion">提交注销申请</button>
          </template>
          <text v-if="error" class="error block">{{ error }}</text>
        </view>
      </view>
      <button class="btn ghost block" @click="leave">退出登录</button>
    </template>
  </view>
</template>

<style scoped>
.block { display: block; margin-top: 16rpx; }
.block-tight { display: block; }
.small { font-size: 28rpx; }
.small-text { font-size: 24rpx; }
.grow { flex: 1; min-width: 0; overflow-wrap: anywhere; }
.item { padding: 24rpx 0; border-bottom: 1px solid #eef1f6; }
.panel { padding: 8rpx 0 24rpx; border-bottom: 1px solid #eef1f6; }
.actions { display: flex; gap: 24rpx; flex: none; }
.link { color: #2563eb; font-size: 26rpx; }
.link.danger { color: #b91c1c; }
.center { text-align: center; }
.device { padding: 18rpx 0; border-bottom: 1px solid #eef1f6; }
.device:last-child { border-bottom: none; }
.warn { border: 2rpx solid #fcd34d; background: #fffbeb; }
</style>
