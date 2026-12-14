<script setup lang="ts">
// V0.14: confirm a desktop or web sign-in by scanning its QR code. The mini program uses the camera
// (uni.scanCode); the H5 build, which has no scanner, accepts the code pasted instead.
import { ref } from 'vue'
import { onLoad } from '@dcloudio/uni-app'
import { api, session } from '../../api'
import { toast } from '../../format'

const BROWSER = process.env.UNI_PLATFORM === 'h5'
const code = ref('')
const typed = ref('')
const device = ref('')
const step = ref<'scan' | 'confirm' | 'done' | 'declined'>('scan')
const busy = ref(false)

function parse(raw: string) {
  const m = /^(?:starhub:qr:)?([0-9a-f]{32})$/.exec(raw.trim().toLowerCase())
  return m ? m[1] : ''
}

async function claim(raw: string) {
  const c = parse(raw)
  if (!c) return toast('这不是星集的登录二维码')
  busy.value = true
  try {
    const r = await api<{ device: string }>('/auth/qr/scan', { body: { code: c } })
    code.value = c
    device.value = r.device
    step.value = 'confirm'
  } catch (e) {
    toast((e as Error).message)
  } finally {
    busy.value = false
  }
}

function scan() {
  uni.scanCode({
    onlyFromCamera: true,
    scanType: ['qrCode'],
    success: (r) => claim(r.result),
    fail: () => toast('没有扫到二维码'),
  })
}

async function decide(approve: boolean) {
  busy.value = true
  try {
    await api('/auth/qr/confirm', { body: { code: code.value, approve } })
    step.value = approve ? 'done' : 'declined'
  } catch (e) {
    toast((e as Error).message)
    step.value = 'scan'
  } finally {
    busy.value = false
  }
}

onLoad((q) => {
  if (!session.profile) uni.redirectTo({ url: '/pages/login/index' })
  else if (q?.c) claim(q.c as string)
})
</script>

<template>
  <view class="wrap">
    <view v-if="step === 'scan'" class="card">
      <text class="title">登录电脑上的星集</text>
      <text class="muted block">在电脑上打开星集桌面端或网页，选择“扫码登录”，再扫描屏幕上的二维码。</text>
      <button v-if="!BROWSER" class="btn block" :disabled="busy" data-test="qr-scan" @click="scan">扫一扫</button>
      <template v-else>
        <input v-model="typed" class="input block" placeholder="粘贴二维码内容" data-test="qr-input" />
        <button class="btn block" :disabled="busy" data-test="qr-claim" @click="claim(typed)">下一步</button>
      </template>
    </view>
    <view v-else-if="step === 'confirm'" class="card center">
      <text class="title">确认登录</text>
      <text class="block device" data-test="qr-device">{{ device }}</text>
      <text class="muted block">将以 {{ session.profile?.username }} 的身份登录。如果不是你本人操作，请点“取消”。</text>
      <button class="btn block" :disabled="busy" data-test="qr-approve" @click="decide(true)">确认登录</button>
      <button class="btn ghost block" :disabled="busy" data-test="qr-decline" @click="decide(false)">取消</button>
    </view>
    <view v-else class="card center" data-test="qr-result">
      <text class="title">{{ step === 'done' ? '已确认登录' : '已取消登录' }}</text>
      <text class="muted block">{{ step === 'done' ? '可以回到电脑上继续使用了。' : '电脑上不会登录。' }}</text>
      <button class="btn ghost block" data-test="qr-again" @click="step = 'scan'">再扫一个</button>
    </view>
  </view>
</template>

<style scoped>
.block { display: block; margin-top: 18rpx; }
.center { text-align: center; }
.device { font-size: 34rpx; font-weight: 600; }
</style>
