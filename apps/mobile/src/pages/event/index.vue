<script setup lang="ts">
import { computed, ref } from 'vue'
import { onLoad } from '@dcloudio/uni-app'
import { api } from '../../api'
import { when, toast } from '../../format'
import type { CampusEvent } from '../../types'
import EventCover from '../../components/EventCover.vue'

const event = ref<CampusEvent>()
const failed = ref('')
const busy = ref(false)
const code = ref('')
let id = ''

async function load() {
  try {
    event.value = await api<CampusEvent>('/events/' + id)
  } catch (e) {
    failed.value = (e as { status?: number }).status === 404 ? '活动不存在或不属于本校区' : (e as Error).message
  }
}
onLoad((q) => {
  id = String(q?.id ?? '')
  load()
})
const started = computed(() => !!event.value && Date.parse(event.value.startsAt) <= Date.now())
const full = computed(() => !!event.value && event.value.enrolled >= event.value.capacity)

async function run(path: string, method: string, body?: object, done?: string) {
  busy.value = true
  try {
    event.value = await api<CampusEvent>(`/events/${id}/${path}`, { method, body })
    if (done) toast(done)
  } catch (e) {
    toast((e as Error).message)
    load()
  } finally {
    busy.value = false
  }
}
const enroll = () => run('enrollment', 'POST', undefined, '报名成功')
const cancel = () => run('enrollment', 'DELETE', undefined, '已取消报名')
const checkIn = () => run('checkin', 'POST', { code: code.value }, '签到成功')
</script>

<template>
  <view class="wrap">
    <view v-if="event" class="card">
      <EventCover v-if="event.cover" :id="event.cover.id" class="cover" />
      <text class="title">{{ event.title }}</text>
      <text class="muted block">{{ when(event.startsAt) }} – {{ when(event.endsAt) }}</text>
      <text class="muted block">{{ event.place }} · 发起人 {{ event.organizerName }}</text>
      <text v-if="event.detail" class="detail">{{ event.detail }}</text>
      <view class="stats">
        <view><text class="num" data-test="enrolled">{{ event.enrolled }}</text><text class="muted"> / {{ event.capacity }} 已报名</text></view>
        <view><text class="num">{{ event.checkedIn }}</text><text class="muted"> 已签到</text></view>
      </view>
    </view>

    <view v-if="event?.organizer" class="card code-card">
      <text class="muted">现场签到码（只有你能看到）</text>
      <text class="code" data-test="checkin-code">{{ event.checkinCode }}</text>
      <text class="muted">开始前 30 分钟开放签到，报名的同学输入这 6 位数字即可。</text>
    </view>

    <view v-else-if="event" class="card">
      <template v-if="event.myCheckedInAt">
        <text class="tag green" data-test="my-state">已签到</text>
        <text class="muted block">签到时间 {{ when(event.myCheckedInAt) }}</text>
      </template>
      <template v-else-if="event.myState === 'ENROLLED'">
        <text class="tag green" data-test="my-state">已报名</text>
        <view class="row checkin">
          <input v-model="code" class="input grow" type="number" maxlength="6" placeholder="输入 6 位签到码" data-test="code-input" />
          <button class="btn mini" :disabled="busy || code.length !== 6" data-test="checkin" @click="checkIn">签到</button>
        </view>
        <button v-if="!started" class="btn danger block" :disabled="busy" data-test="cancel" @click="cancel">取消报名</button>
      </template>
      <template v-else>
        <button class="btn block" :disabled="busy || full || started" data-test="enroll" @click="enroll">
          {{ started ? '报名已截止' : full ? '名额已满' : '立即报名' }}
        </button>
      </template>
    </view>
    <view v-if="failed" class="empty">{{ failed }}</view>
  </view>
</template>

<style scoped>
.block { display: block; margin-top: 12rpx; }
.cover { display: block; margin: -28rpx -28rpx 24rpx; }
.detail { display: block; margin-top: 20rpx; color: #374151; white-space: pre-wrap; }
.stats { display: flex; gap: 48rpx; margin-top: 24rpx; }
.num { font-size: 44rpx; font-weight: 700; color: #2563eb; }
.code-card { display: flex; flex-direction: column; align-items: center; gap: 12rpx; text-align: center; }
.code { font-size: 80rpx; font-weight: 700; letter-spacing: 16rpx; color: #111827; font-family: Menlo, Consolas, monospace; }
.checkin { margin-top: 20rpx; }
.grow { flex: 1; }
.mini { height: 84rpx; line-height: 84rpx; margin: 0; }
</style>
