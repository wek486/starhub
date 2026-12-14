<script setup lang="ts">
import { reactive, ref } from 'vue'
import { api, newKey } from '../../api'
import { toast } from '../../format'
import type { Errand } from '../../types'

const form = reactive({ title: '', pickup: '', dropoff: '', note: '', reward: '5' })
const busy = ref(false)
const error = ref('')
let key = newKey()

async function submit() {
  const yuan = Number(form.reward)
  if (form.title.trim().length < 2) return (error.value = '标题至少 2 个字')
  if (form.pickup.trim().length < 2 || form.dropoff.trim().length < 2) return (error.value = '请填写取件和送达地点')
  if (!(yuan >= 1 && yuan <= 200)) return (error.value = '酬金应为 1～200 元')
  busy.value = true
  error.value = ''
  try {
    const e = await api<Errand>('/errands', {
      body: { title: form.title, pickup: form.pickup, dropoff: form.dropoff, note: form.note, rewardCent: Math.round(yuan * 100) },
      key,
    })
    key = newKey()
    toast('已发布到跑腿大厅')
    uni.redirectTo({ url: '/pages/errand/index?id=' + e.id })
  } catch (e) {
    // Same key on the next tap: a request that did reach the server is not posted twice.
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <view class="wrap">
    <view class="card">
      <view class="field">
        <text class="label">要帮什么忙</text>
        <input v-model="form.title" class="input" maxlength="60" placeholder="例如 帮取一个中通快递" data-test="title" />
      </view>
      <view class="field">
        <text class="label">取件地点</text>
        <input v-model="form.pickup" class="input" maxlength="80" placeholder="例如 菜鸟驿站 3 号柜" data-test="pickup" />
      </view>
      <view class="field">
        <text class="label">送达地点</text>
        <input v-model="form.dropoff" class="input" maxlength="80" placeholder="例如 北区 6 号楼楼下" data-test="dropoff" />
      </view>
      <view class="field">
        <text class="label">备注（仅接单人可见）</text>
        <textarea v-model="form.note" class="textarea" maxlength="300" placeholder="取件码、联系方式、注意事项" data-test="note" />
      </view>
      <view class="field">
        <text class="label">酬金（元，当面结算）</text>
        <input v-model="form.reward" class="input" type="digit" data-test="reward" />
      </view>
      <button class="btn" :disabled="busy" data-test="submit" @click="submit">{{ busy ? '发布中…' : '发布跑腿' }}</button>
      <text v-if="error" class="error">{{ error }}</text>
    </view>
  </view>
</template>
