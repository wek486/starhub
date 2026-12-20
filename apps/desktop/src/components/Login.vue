<script setup lang="ts">
import { onUnmounted, ref } from 'vue'
import QRCode from 'qrcode'
import { login, qrPoll } from '../auth'
import { qrStart, type QrTicket } from '../api'
import { errorText } from '../im/format'

const username = ref('')
const password = ref('')
const campusId = ref(1)
const busy = ref(false)
const message = ref('')

// V0.14: password or QR. The QR mode shows a code that a signed-in phone confirms; Rust polls Core.
const mode = ref<'qr' | 'password'>('qr')
const ticket = ref<QrTicket>()
const svg = ref('')
const qrState = ref<'loading' | 'PENDING' | 'SCANNED' | 'EXPIRED' | 'REJECTED' | 'ERROR'>('loading')
const scannedBy = ref('')
let timer = 0
let alive = true

async function freshQr() {
  clearTimeout(timer)
  qrState.value = 'loading'
  try {
    const t = await qrStart()
    ticket.value = t
    svg.value = await QRCode.toString('starhub:qr:' + t.code, { type: 'svg', margin: 1, errorCorrectionLevel: 'M' })
    qrState.value = 'PENDING'
    timer = window.setTimeout(poll, 1500)
  } catch (e) {
    qrState.value = 'ERROR'
    message.value = errorText(e, '无法连接服务器')
  }
}

async function poll() {
  if (!alive || mode.value !== 'qr') return
  try {
    const r = await qrPoll()
    if (r.state === 'CONFIRMED') return
    if (r.state === 'EXPIRED' || r.state === 'REJECTED') {
      qrState.value = r.state
      return
    }
    qrState.value = r.state
    scannedBy.value = r.scannedBy ?? ''
  } catch {
    // network hiccup or 429: keep the code and try again a little later
  }
  timer = window.setTimeout(poll, qrState.value === 'SCANNED' ? 1000 : 1500)
}

function pick(m: 'qr' | 'password') {
  mode.value = m
  message.value = ''
  clearTimeout(timer)
  if (m === 'qr') freshQr()
}

onUnmounted(() => {
  alive = false
  clearTimeout(timer)
})
freshQr()

async function submit() {
  if (busy.value || !username.value.trim() || !password.value) return
  busy.value = true
  message.value = ''
  try {
    await login(username.value.trim(), password.value, campusId.value)
  } catch (e) {
    message.value = errorText(e, '校区、账号或密码不正确')
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <main class="login">
    <aside class="scene">
      <div class="brand">星集 <b>StarHub</b></div>
      <h2>在校园里，聊点新鲜事。</h2>
      <p>从一件闲置开始，和同校的朋友打个招呼。</p>
      <img src="../campus.svg" alt="" />
    </aside>
    <form class="login-card" @submit.prevent="submit">
      <h1>登录星集</h1>
      <div class="login-mode" :class="{ password: mode==='password' }" role="tablist">
        <button type="button" role="tab" :aria-selected="mode === 'qr'" data-test="mode-qr" @click="pick('qr')">扫码登录</button>
        <button type="button" role="tab" :aria-selected="mode === 'password'" data-test="mode-password"
          @click="pick('password')">账号登录</button>
      </div>
      <div v-if="mode === 'qr'" class="qr-login" :data-state="qrState" :data-code="ticket?.code" data-test="qr-panel">
        <div class="qr-box" :class="{ dim: qrState !== 'PENDING' }">
          <div v-if="svg" class="qr-image" role="img" aria-label="登录二维码" v-html="svg" />
          <button v-if="['EXPIRED', 'REJECTED', 'ERROR'].includes(qrState)" type="button" class="qr-refresh"
            data-test="qr-refresh" @click="freshQr">刷新二维码</button>
        </div>
        <p class="qr-status" data-test="qr-status" aria-live="polite">
          <template v-if="qrState === 'loading'">正在生成二维码…</template>
          <template v-else-if="qrState === 'PENDING'">打开星集小程序，微信一键登录后<br />进入「我的」选择「扫码登录电脑」</template>
          <template v-else-if="qrState === 'SCANNED'">{{ scannedBy }} 已扫码，请在手机上确认</template>
          <template v-else-if="qrState === 'EXPIRED'">二维码已失效，请刷新</template>
          <template v-else-if="qrState === 'REJECTED'">已在手机上取消登录</template>
          <template v-else>{{ message }}</template>
        </p>
      </div>
      <template v-else>
        <label
          >所在校区
          <select v-model.number="campusId">
            <option :value="1">湖畔校区</option>
            <option :value="2">松林校区</option>
          </select>
        </label>
        <label
          >账号
          <input v-model="username" autocomplete="username" placeholder="学号或用户名" />
        </label>
        <label
          >密码
          <input v-model="password" type="password" autocomplete="current-password" placeholder="密码" />
        </label>
        <p v-if="message" class="login-error" role="alert">{{ message }}</p>
        <button class="primary" type="submit" :disabled="busy || !username.trim() || !password">
          {{ busy ? '登录中…' : '登录' }}
        </button>
      </template>
    </form>
  </main>
</template>
