<script setup lang="ts">
import { ref } from 'vue'
import { onLoad } from '@dcloudio/uni-app'
import { api, newKey } from '../../api'
import { ago, KIND, toast } from '../../format'
import type { Topic, TopicComment } from '../../types'

const topic = ref<Topic>()
const comments = ref<TopicComment[]>([])
const reported = ref(false)
const draft = ref('')
const failed = ref('')
const sending = ref(false)
let id = ''
let key = newKey()

function adopt(d: { post: Topic | null; comments: TopicComment[]; reported: boolean }) {
  if (!d.post) {
    failed.value = '帖子已被隐藏，等待平台核实'
    topic.value = undefined
    return
  }
  topic.value = d.post
  comments.value = d.comments
  reported.value = d.reported
}
async function load() {
  try {
    adopt(await api('/posts/' + id))
  } catch (e) {
    failed.value = (e as { status?: number }).status === 404 ? '帖子不存在、已归档或被隐藏' : (e as Error).message
  }
}
onLoad((q) => {
  id = String(q?.id ?? '')
  load()
})
async function send() {
  if (!draft.value.trim()) return
  sending.value = true
  try {
    adopt(await api(`/posts/${id}/comments`, { body: { body: draft.value }, key }))
    draft.value = ''
    key = newKey()
  } catch (e) {
    toast((e as Error).message)
  } finally {
    sending.value = false
  }
}
async function act(action: 'resolve' | 'archive') {
  try {
    topic.value = await api<Topic>(`/posts/${id}/${action}`, { body: {} })
    toast(action === 'resolve' ? '已标记为已解决' : '已归档，只在“我的”里可见')
  } catch (e) {
    toast((e as Error).message)
  }
}
function report() {
  uni.showActionSheet({
    itemList: ['广告或刷屏', '虚假信息', '人身攻击', '其他违规'],
    success: async (r) => {
      const reason = ['广告或刷屏', '虚假信息', '人身攻击', '其他违规'][r.tapIndex]
      try {
        adopt(await api(`/posts/${id}/reports`, { body: { reason } }))
        reported.value = true
        toast('已收到举报，多人举报后会先隐藏')
      } catch (e) {
        toast((e as Error).message)
      }
    },
  })
}
</script>

<template>
  <view class="wrap">
    <view v-if="topic" class="card">
      <view class="row">
        <text :class="['tag', KIND[topic.kind].tone]">{{ KIND[topic.kind].text }}</text>
        <text v-if="topic.state === 'RESOLVED'" class="tag gray" data-test="resolved">已解决</text>
        <text v-if="topic.state === 'ARCHIVED'" class="tag gray">已归档</text>
        <text v-if="topic.state === 'HIDDEN'" class="tag red">已隐藏</text>
      </view>
      <text class="title block">{{ topic.title }}</text>
      <text class="muted block">{{ topic.authorName }} · {{ ago(topic.createdAt) }}{{ topic.place ? ' · ' + topic.place : '' }}</text>
      <text class="body" data-test="topic-body-text">{{ topic.body }}</text>
      <text v-if="topic.hiddenReason" class="error">{{ topic.hiddenReason }}</text>
      <view class="actions">
        <button v-if="topic.mine && topic.kind !== 'POST' && topic.state === 'VISIBLE'" class="btn ghost mini" data-test="resolve" @click="act('resolve')">标记已解决</button>
        <button v-if="topic.mine && (topic.state === 'RESOLVED' || (topic.kind === 'POST' && topic.state === 'VISIBLE'))" class="btn ghost mini" data-test="archive" @click="act('archive')">归档</button>
        <button v-if="!topic.mine" class="btn danger mini" :disabled="reported" data-test="report" @click="report">{{ reported ? '已举报' : '举报' }}</button>
      </view>
    </view>
    <view v-if="topic" class="card">
      <text class="title small">评论 {{ comments.length }}</text>
      <view v-for="c in comments" :key="c.id" class="comment" data-test="comment">
        <text class="who">{{ c.authorName }}</text>
        <text class="what">{{ c.body }}</text>
        <text class="muted">{{ ago(c.createdAt) }}</text>
      </view>
      <view v-if="['VISIBLE', 'RESOLVED'].includes(topic.state)" class="row reply">
        <input v-model="draft" class="input grow" maxlength="300" placeholder="说点什么" data-test="comment-input" @confirm="send" />
        <button class="btn mini" :disabled="sending" data-test="comment-send" @click="send">发送</button>
      </view>
    </view>
    <view v-if="failed" class="empty">{{ failed }}</view>
  </view>
</template>

<style scoped>
.block { display: block; margin-top: 12rpx; }
.body { display: block; margin-top: 20rpx; white-space: pre-wrap; color: #1f2937; }
.actions { display: flex; gap: 16rpx; margin-top: 24rpx; }
.mini { height: 60rpx; line-height: 60rpx; font-size: 24rpx; padding: 0 26rpx; margin: 0; }
.small { font-size: 28rpx; }
.comment { padding: 18rpx 0; border-bottom: 2rpx solid #f3f4f6; display: flex; flex-direction: column; gap: 4rpx; }
.who { font-size: 24rpx; color: #2563eb; }
.what { white-space: pre-wrap; }
.reply { margin-top: 20rpx; }
.grow { flex: 1; }
</style>
