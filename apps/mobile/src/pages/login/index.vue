<script setup lang="ts">
import { ref } from 'vue'
import { onLoad } from '@dcloudio/uni-app'
import { login, loginWechat, bindWechat } from '../../api'
import { toast } from '../../format'

const campuses = [{ id: 1, name: '湖畔校区' }, { id: 2, name: '松林校区' }]
const campus = ref(0)
const username = ref('')
const password = ref('')
const busy = ref(false)
const error = ref('')
const first = ref(false)
const linking = ref(false)
const scanAfter = ref(false)
onLoad(q => { scanAfter.value = q?.next === 'qr' })

function enter() {
  if (scanAfter.value) uni.redirectTo({ url: '/pages/qr/index' })
  else if (getCurrentPages().length > 1) uni.navigateBack()
  else uni.switchTab({ url: '/pages/market/index' })
}

async function submit() {
  if (busy.value) return
  if (!username.value || !password.value) {
    error.value = '请输入账号和密码'
    return
  }
  busy.value = true
  error.value = ''
  try {
    await login(username.value.trim(), password.value, campuses[campus.value].id)
    if (linking.value) {
      try {
        await bindWechat(password.value)
        toast('已登录并绑定微信')
      } catch (e) {
        uni.showModal({ title: '已登录，微信绑定未完成', content: (e as Error).message + '。可在「我的」中重新绑定。', showCancel: false, complete: enter })
        return
      }
    } else toast('登录成功')
    enter()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    password.value = ''
    busy.value = false
  }
}

async function wechat(register = false) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    if (await loginWechat(register ? campuses[campus.value].id : undefined)) {
      toast('微信登录成功')
      enter()
    } else {
      first.value = true
      linking.value = false
    }
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
const go = (url: string) => uni.navigateTo({ url })
</script>

<template>
  <view class="wrap">
    <view class="hero">
      <image src="/static/campus.png" mode="aspectFill" />
      <view class="intro">
        <text class="logo">{{ first ? '加入星集' : '登录星集' }}</text>
        <text class="muted">{{ scanAfter ? '登录后继续扫码' : '和同校的朋友打个招呼' }}</text>
      </view>
    </view>
    <view class="card">
      <!-- #ifdef MP-WEIXIN -->
      <template v-if="!first && !linking">
        <button class="btn wechat" data-test="wx-login" :disabled="busy" @click="wechat()">微信一键登录</button>
        <text class="muted hint">已绑定的微信会直接登录，首次使用可选择新建或绑定账号。</text>
        <view class="divider">账号密码登录</view>
      </template>
      <view v-if="first" class="notice-bar">当前微信还未绑定星集。请选择所在校区，新账号会自动绑定当前微信。已有账号请选择下方的绑定入口，保留原有订单和消息。</view>
      <view v-if="linking" class="notice-bar">输入原星集账号和密码，登录后将绑定当前微信。</view>
      <!-- #endif -->
      <view class="field">
        <text class="label">校区</text>
        <picker :range="campuses" range-key="name" :value="campus" @change="campus = Number($event.detail.value)">
          <view class="input picker between" data-test="campus">{{ campuses[campus].name }}<text>⌄</text></view>
        </picker>
      </view>
      <template v-if="first">
        <button class="btn wechat" data-test="wx-create" :disabled="busy" @click="wechat(true)">在{{ campuses[campus].name }}创建账号并绑定</button>
        <button class="btn ghost" data-test="wx-existing" :disabled="busy" @click="first=false;linking=true;error=''">绑定已有星集账号</button>
      </template>
      <template v-else>
      <view class="field">
        <text class="label">账号</text>
        <input v-model="username" class="input" placeholder="例如 student1" data-test="username" />
      </view>
      <view class="field">
        <text class="label">密码</text>
        <input v-model="password" class="input" password placeholder="请输入密码" data-test="password" @confirm="submit" />
      </view>
      <button class="btn" :disabled="busy" data-test="login" @click="submit">{{ busy ? '正在验证…' : linking ? '登录并绑定微信' : '登录' }}</button>
      <text class="forgot" data-test="forgot" @click="go('/pages/account/forgot')">忘记密码？用绑定的邮箱找回</text>
      </template>
      <button v-if="first || linking" class="btn ghost" :disabled="busy" @click="first=false;linking=false;error=''">返回登录</button>
      <text v-if="error" class="error" data-test="login-error">{{ error }}</text>
    </view>
  </view>
</template>

<style scoped>
.hero { position: relative; height: 220rpx; margin-bottom: 26rpx; border-radius: 26rpx; overflow: hidden; background: #d9eeff; }
.hero image { width: 71%; height: 100%; position: absolute; right: 0; }
.intro { position: relative; height: 100%; display: flex; flex-direction: column; justify-content: center; padding-left: 30rpx; background: linear-gradient(90deg,#d9eeff 32%, transparent 66%); }
.intro .muted { color: #355879; }
.logo { font-size: 46rpx; font-weight: 700; margin-bottom: 6rpx; }
.picker { line-height: 84rpx; }
.btn { margin-top: 12rpx; }
.wechat { background: #068557; margin-top: 0; }
.forgot { display: block; margin-top: 22rpx; text-align: center; color: #2563eb; font-size: 26rpx; }
.hint,.error { display: block; margin-top: 16rpx; }
.divider { display:flex; align-items:center; gap:22rpx; font-size:24rpx; color:#546884; margin:32rpx 0; }
.divider::before,.divider::after { content:''; flex:1; height:2rpx; background:#e0e7f1; }
</style>
