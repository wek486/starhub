<script setup lang="ts">
import { reactive, ref } from 'vue'
import { api, newKey } from '../../api'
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

async function submit() {
  const startsAt = new Date(`${form.date}T${form.start}:00`)
  let endsAt = new Date(`${form.date}T${form.end}:00`)
  if (endsAt <= startsAt) endsAt = new Date(endsAt.getTime() + 86400000)   // ends after midnight
  busy.value = true
  error.value = ''
  try {
    const e = await api<CampusEvent>('/events', {
      body: { title: form.title, place: form.place, detail: form.detail, capacity: Number(form.capacity),
        startsAt: startsAt.toISOString(), endsAt: endsAt.toISOString() },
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
      <button class="btn" :disabled="busy" data-test="event-submit" @click="submit">{{ busy ? '发布中…' : '发布活动' }}</button>
      <text v-if="error" class="error">{{ error }}</text>
    </view>
  </view>
</template>

<style scoped>
.pick { line-height: 84rpx; min-width: 120rpx; text-align: center; }
.textarea { width: auto; }
</style>
