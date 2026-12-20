<script setup lang="ts">
// V0.14: QR sign-in panel on the login page. Shows a fresh code, polls every 1.5 s, and asks for a new
// one when the code expires, is declined or has been used. The secret never leaves this page.
import { onMounted, onUnmounted, ref } from 'vue'
import QRCode from 'qrcode'
import { RefreshCw, Smartphone, CircleCheck } from 'lucide-vue-next'
import { qrPoll, qrStart, type QrTicket } from './auth'

const svg = ref('')
const ticket = ref<QrTicket>()
const state = ref<'loading' | 'PENDING' | 'SCANNED' | 'EXPIRED' | 'REJECTED' | 'ERROR'>('loading')
const scannedBy = ref('')
const note = ref('')
const remaining = ref(0)
let clock = 0
let timer = 0
let stopped = false

async function fresh() {
  clearTimeout(timer)
  clearInterval(clock)
  state.value = 'loading'
  note.value = ''
  try {
    const t = await qrStart()
    if (stopped) return
    ticket.value = t
    const deadline = Date.now() + t.expiresIn * 1000
    remaining.value = t.expiresIn
    clock = window.setInterval(() => {
      remaining.value = Math.max(0, Math.ceil((deadline - Date.now()) / 1000))
      if (!remaining.value || !['PENDING','SCANNED'].includes(state.value)) clearInterval(clock)
    }, 1000)
    svg.value = await QRCode.toString('starhub:qr:' + t.code, { type: 'svg', margin: 1, errorCorrectionLevel: 'M' })
    state.value = 'PENDING'
    schedule()
  } catch (e) {
    state.value = 'ERROR'
    note.value = e instanceof Error && !(e instanceof TypeError) ? e.message : '无法连接登录服务'
  }
}

function schedule() {
  if (!stopped) timer = window.setTimeout(poll, 1500)
}

async function poll() {
  const t = ticket.value
  if (!t || stopped) return
  try {
    const r = await qrPoll(t)
    if (r.state === 'CONFIRMED') return
    if (r.state === 'REJECTED') {
      state.value = 'REJECTED'
      return
    }
    state.value = r.state
    scannedBy.value = r.scannedBy ?? ''
    schedule()
  } catch (e) {
    const status = (e as { status?: number }).status
    if (status === 410) state.value = 'EXPIRED'
    else if (status === 429) {
      if (!stopped) timer = window.setTimeout(poll, 5000)
    } else {
      state.value = 'ERROR'
      note.value = e instanceof Error && !(e instanceof TypeError) ? e.message : '网络不可用'
    }
  }
}

onMounted(fresh)
onUnmounted(() => {
  stopped = true
  clearTimeout(timer)
  clearInterval(clock)
})
</script>

<template>
  <div class="qr-login" :data-state="state" :data-code="ticket?.code" data-test="qr-panel">
    <div class="qr-box" :class="{ dim: state !== 'PENDING' }">
      <div v-if="svg" class="qr-image" role="img" aria-label="登录二维码" v-html="svg" />
      <CircleCheck v-if="state === 'SCANNED'" class="qr-checked" :size="58" aria-hidden="true" />
      <button v-if="['EXPIRED', 'REJECTED', 'ERROR'].includes(state)" type="button" class="qr-refresh"
        data-test="qr-refresh" @click="fresh">
        <RefreshCw :size="18" />刷新二维码
      </button>
    </div>
    <p class="qr-status" data-test="qr-status" aria-live="polite">
      <template v-if="state === 'loading'">正在生成二维码…</template>
      <template v-else-if="state === 'PENDING'"><Smartphone :size="17" />星集小程序 → 我的 → 扫码登录电脑</template>
      <template v-else-if="state === 'SCANNED'">{{ scannedBy }} 已扫码，请在手机上确认</template>
      <template v-else-if="state === 'EXPIRED'">二维码已失效，请刷新</template>
      <template v-else-if="state === 'REJECTED'">已在手机上取消登录</template>
      <template v-else>{{ note }}</template>
    </p>
    <small v-if="state === 'PENDING' || state === 'SCANNED'">剩余 {{ remaining }} 秒 · 仅可登录一次</small>
    <small v-if="state === 'PENDING'">首次使用？先在小程序中用微信登录或绑定已有账号。</small>
  </div>
</template>
