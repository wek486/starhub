<script setup lang="ts">
import { reactive, ref } from 'vue'
import { api, newKey, uploadPhoto } from '../../api'
import { toast } from '../../format'
import type { CampusEvent } from '../../types'

const pad = (n: number) => String(n).padStart(2, '0')
const tomorrow = new Date(Date.now() + 86400000)
const form = reactive({
  title: '', place: '', detail: '', capacity: '30',
  date: `${tomorrow.getFullYear()}-${pad(tomorrow.getMonth() + 1)}-${pad(tomorrow.getDate())}`,
  start: '19:00', end: '21:00',
})
const busy = ref(false)
const error = ref('')
let key = newKey()
const cover = ref('')                                    // local preview path
let coverId = ''

function pickCover() {
  uni.chooseImage({
    count: 1, sizeType: ['compressed'],
    success: (r) => {
      cover.value = r.tempFilePaths[0]
      coverId = ''
    },
  })
}
function dropCover() {
  cover.value = ''
  coverId = ''
}

async function submit() {
  const startsAt = new Date(`${form.date}T${form.start}:00`)
  let endsAt = new Date(`${form.date}T${form.end}:00`)
  if (endsAt <= startsAt) endsAt = new Date(endsAt.getTime() + 86400000)   // ends after midnight
  busy.value = true
  error.value = ''
  try {
    if (cover.value && !coverId) coverId = await uploadPhoto(cover.value)
    const e = await api<CampusEvent>('/events', {
      body: { title: form.title, place: form.place, detail: form.detail, capacity: Number(form.capacity),
        startsAt: startsAt.toISOString(), endsAt: endsAt.toISOString(),
        coverId: coverId || undefined },
      key,
    })
    key = newKey()
    toast('活动已发布')
    uni.redirectTo({ url: '/pages/event/index?id=' + e.id })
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
      <view class="field"><text class="label">活动名称</text><input v-model="form.title" class="input" maxlength="60" data-test="event-title" /></view>
      <view class="field"><text class="label">地点</text><input v-model="form.place" class="input" maxlength="60" data-test="event-place" /></view>
      <view class="field">
        <text class="label">日期与时间</text>
        <view class="row">
          <picker mode="date" :value="form.date" @change="form.date = $event.detail.value"><view class="input pick">{{ form.date }}</view></picker>
          <picker mode="time" :value="form.start" @change="form.start = $event.detail.value"><view class="input pick">{{ form.start }}</view></picker>
          <text class="muted">至</text>
          <picker mode="time" :value="form.end" @change="form.end = $event.detail.value"><view class="input pick">{{ form.end }}</view></picker>
        </view>
      </view>
      <view class="field"><text class="label">人数上限</text><input v-model="form.capacity" class="input" type="number" data-test="event-capacity" /></view>
      <view class="field"><text class="label">说明</text><textarea v-model="form.detail" class="textarea" maxlength="500" data-test="event-detail" /></view>
      <view class="field">
        <text class="label">封面照片（可选，JPG 或 PNG，不超过 5 MB）</text>
        <view v-if="cover">
          <image class="preview" :src="cover" mode="aspectFill" />
          <text class="drop" data-test="event-cover-drop" @click="dropCover">移除照片</text>
        </view>
        <button v-else class="btn ghost" data-test="event-cover" @click="pickCover">选择照片</button>
      </view>
      <button class="btn" :disabled="busy" data-test="event-submit" @click="submit">{{ busy ? '发布中…' : '发布活动' }}</button>
      <text v-if="error" class="error">{{ error }}</text>
    </view>
  </view>
</template>

<style scoped>
.pick { line-height: 84rpx; min-width: 120rpx; text-align: center; }
.textarea { width: auto; }
.preview { display: block; width: 100%; height: 340rpx; border-radius: 14rpx; background: #eef2f7; }
.drop { display: inline-block; margin-top: 12rpx; color: #b91c1c; font-size: 26rpx; }
</style>
