<script setup lang="ts">
import { reactive, ref } from 'vue'
import { api, newKey } from '../../api'
import { toast } from '../../format'
import type { Topic } from '../../types'

const kinds = [{ key: 'POST', text: '普通帖子' }, { key: 'LOST', text: '寻物启事' }, { key: 'FOUND', text: '失物招领' }]
const kind = ref(0)
const form = reactive({ title: '', body: '', place: '' })
const busy = ref(false)
const error = ref('')
let key = newKey()

async function submit() {
  busy.value = true
  error.value = ''
  try {
    const t = await api<Topic>('/posts', { body: { kind: kinds[kind.value].key, ...form }, key })
    key = newKey()
    toast('已发布')
    uni.redirectTo({ url: '/pages/topic/index?id=' + t.id })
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
      <view class="kinds">
        <text v-for="(k, i) in kinds" :key="k.key" :class="['chip', kind === i && 'on']" :data-test="'kind-' + k.key" @click="kind = i">{{ k.text }}</text>
      </view>
      <view class="field">
        <text class="label">标题</text>
        <input v-model="form.title" class="input" maxlength="60" placeholder="一句话说清楚" data-test="topic-title" />
      </view>
      <view v-if="kind > 0" class="field">
        <text class="label">{{ kind === 1 ? '在哪里丢的' : '在哪里捡到' }}</text>
        <input v-model="form.place" class="input" maxlength="60" placeholder="例如 二食堂二楼" data-test="topic-place" />
      </view>
      <view class="field">
        <text class="label">正文</text>
        <textarea v-model="form.body" class="textarea tall" maxlength="1000" placeholder="补充细节；不要留下完整手机号等个人信息" data-test="topic-body" />
      </view>
      <button class="btn" :disabled="busy" data-test="topic-submit" @click="submit">{{ busy ? '发布中…' : '发布' }}</button>
      <text v-if="error" class="error">{{ error }}</text>
    </view>
  </view>
</template>

<style scoped>
.kinds { display: flex; gap: 16rpx; margin-bottom: 24rpx; }
.chip { padding: 10rpx 24rpx; border-radius: 999rpx; background: #f3f4f6; color: #374151; font-size: 26rpx; }
.chip.on { background: #2563eb; color: #fff; }
.tall { height: 260rpx; width: auto; }
</style>
