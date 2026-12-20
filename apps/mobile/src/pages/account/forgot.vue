<script setup lang="ts">
import { ref } from 'vue'
import { publicPost } from '../../api'
import { toast } from '../../format'
import { passwordProblem } from '../../account'

// V0.24 password recovery with the verified email. The server answers the same for any pair.
const username = ref('')
const email = ref('')
const code = ref('')
const password = ref('')
const step = ref<'ask' | 'reset'>('ask')
const busy = ref(false)
const error = ref('')
const cooldown = ref(0)
let timer: ReturnType<typeof setInterval> | undefined

function tick() {
  cooldown.value = 60
  clearInterval(timer)
  timer = setInterval(() => { if (--cooldown.value <= 0) clearInterval(timer) }, 1000)
}

async function send() {
  error.value = ''
  if (!username.value.trim() || !email.value.trim()) return (error.value = '请填写账号和绑定的邮箱')
  busy.value = true
  try {
    await publicPost('/auth/password/forgot', { username: username.value.trim(), email: email.value.trim() })
    step.value = 'reset'
    tick()
    toast('如果账号与邮箱匹配，验证码已发送')
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}

async function reset() {
  error.value = ''
  if (!/^\d{6}$/.test(code.value)) return (error.value = '请输入 6 位验证码')
  const problem = passwordProblem(password.value, username.value.trim())
  if (problem) return (error.value = problem)
  busy.value = true
  try {
    await publicPost('/auth/password/reset', { username: username.value.trim(), email: email.value.trim(), code: code.value, password: password.value })
    toast('密码已重置，请重新登录')
    setTimeout(() => uni.redirectTo({ url: '/pages/login/index' }), 600)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <view class="wrap">
    <view class="card">
      <text class="title block-tight">找回星集账号密码</text>
      <text class="muted block">验证码会发到账号已验证的邮箱。没有绑定邮箱的微信用户，请用微信登录后在“账号与安全”设置密码。</text>
      <view class="field top">
        <text class="label">账号</text>
        <input v-model="username" class="input" :disabled="step === 'reset'" placeholder="星集账号" data-test="forgot-username" />
      </view>
      <view class="field">
        <text class="label">绑定的邮箱</text>
        <input v-model="email" class="input" :disabled="step === 'reset'" placeholder="name@example.com" data-test="forgot-email" />
      </view>
      <template v-if="step === 'reset'">
        <view class="field">
          <view class="between">
            <text class="label">验证码</text>
            <text class="link" @click="cooldown <= 0 && !busy && send()">{{ cooldown > 0 ? cooldown + ' 秒后可重发' : '重新发送' }}</text>
          </view>
          <input v-model="code" class="input" type="number" maxlength="6" placeholder="6 位数字" data-test="forgot-code" />
        </view>
        <view class="field">
          <text class="label">新密码</text>
          <input v-model="password" class="input" password maxlength="64" placeholder="8～64 位，字母、数字、符号至少两种" data-test="forgot-password" />
        </view>
        <button class="btn block" :disabled="busy" data-test="forgot-reset" @click="reset">{{ busy ? '正在重置…' : '重置密码' }}</button>
        <button class="btn ghost block" :disabled="busy" @click="step = 'ask'; code = ''; error = ''">更换账号或邮箱</button>
      </template>
      <button v-else class="btn block" :disabled="busy" data-test="forgot-send" @click="send">{{ busy ? '正在发送…' : '发送验证码' }}</button>
      <text v-if="error" class="error block" data-test="forgot-error">{{ error }}</text>
    </view>
  </view>
</template>

<style scoped>
.block-tight { display: block; }
.block { display: block; margin-top: 16rpx; }
.top { margin-top: 32rpx; }
.link { color: #2563eb; font-size: 24rpx; margin-bottom: 10rpx; }
</style>
