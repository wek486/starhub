<script setup lang="ts">
import { ref } from 'vue'
import { login } from '../../api'
import { toast } from '../../format'

const campuses = [{ id: 1, name: '湖畔校区' }, { id: 2, name: '松林校区' }]
const campus = ref(0)
const username = ref('')
const password = ref('')
const busy = ref(false)
const error = ref('')

async function submit() {
  if (!username.value || !password.value) {
    error.value = '请输入账号和密码'
    return
  }
  busy.value = true
  error.value = ''
  try {
    await login(username.value.trim(), password.value, campuses[campus.value].id)
    toast('登录成功')
    const pages = getCurrentPages()
    if (pages.length > 1) uni.navigateBack()
    else uni.switchTab({ url: '/pages/market/index' })
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}

function wechat() {
  toast('需要在微信公众平台配置 AppID 后才能使用')
}
</script>

<template>
  <view class="wrap">
    <view class="hero">
      <text class="logo">星集</text>
      <text class="muted">校园二手、商家好券和同校跑腿</text>
    </view>
    <view class="card">
      <view class="field">
        <text class="label">校区</text>
        <picker :range="campuses" range-key="name" :value="campus" @change="campus = Number($event.detail.value)">
          <view class="input picker" data-test="campus">{{ campuses[campus].name }}</view>
        </picker>
      </view>
      <view class="field">
        <text class="label">账号</text>
        <input v-model="username" class="input" placeholder="例如 student1" data-test="username" />
      </view>
      <view class="field">
        <text class="label">密码</text>
        <input v-model="password" class="input" password placeholder="请输入密码" data-test="password" @confirm="submit" />
      </view>
      <button class="btn" :disabled="busy" data-test="login" @click="submit">{{ busy ? '登录中…' : '登录' }}</button>
      <text v-if="error" class="error" data-test="login-error">{{ error }}</text>
    </view>
    <view class="card bind">
      <view class="between">
        <view>
          <text class="title small">微信一键登录</text>
          <text class="muted block">首次登录后绑定微信，下次免密进入</text>
        </view>
        <button class="btn ghost mini" @click="wechat">未配置</button>
      </view>
      <text class="muted block">本地演示没有小程序 AppID，绑定接口为模拟状态，统一使用账号密码登录。</text>
    </view>
  </view>
</template>

<style scoped>
.hero { padding: 60rpx 8rpx 40rpx; display: flex; flex-direction: column; gap: 8rpx; }
.logo { font-size: 56rpx; font-weight: 700; color: #2563eb; letter-spacing: 4rpx; }
.picker { line-height: 84rpx; }
.btn { margin-top: 12rpx; }
.bind .small { font-size: 28rpx; }
.block { display: block; margin-top: 6rpx; }
.mini { height: 60rpx; line-height: 60rpx; font-size: 24rpx; margin: 0; }
</style>
