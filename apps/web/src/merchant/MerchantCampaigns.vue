<script setup lang="ts">
import { onMounted, reactive, ref, watch } from 'vue'
import { api } from '../auth'
import { CAMPAIGN_STATE, reason, shopPath, type Campaign, type Shop } from './types'

// Manager drafts a limited-quantity campaign for their own shop. The platform reviews and warms it
// up in RuoYi (限量活动); a draft never goes live on its own.
const props = defineProps<{ shop: Shop }>()
const list = ref<Campaign[]>([])
const local = (offsetDays: number, hour: number) => {
  const d = new Date(Date.now() + offsetDays * 86400000)
  d.setHours(hour, 0, 0, 0)
  return new Date(d.getTime() - d.getTimezoneOffset() * 60000).toISOString().slice(0, 16)
}
const form = reactive({ title: '', description: '', startAt: local(1, 12), endAt: local(1, 14), voucherExpiresAt: local(8, 23), total: 50 })
const busy = ref(false),
  error = ref(''),
  done = ref('')
const fmt = (iso: string) => new Date(iso).toLocaleString('zh-CN', { hour12: false, month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' })

async function load() {
  try {
    list.value = await api<Campaign[]>(shopPath(props.shop, '/campaigns'))
  } catch (e) {
    error.value = reason(e, '活动列表加载失败。')
  }
}
async function submit() {
  if (busy.value) return
  busy.value = true
  error.value = done.value = ''
  try {
    const iso = (v: string) => new Date(v).toISOString()
    await api(shopPath(props.shop, '/campaigns'), {
      method: 'POST',
      body: JSON.stringify({ ...form, startAt: iso(form.startAt), endAt: iso(form.endAt), voucherExpiresAt: iso(form.voucherExpiresAt) }),
    })
    done.value = '草稿已提交，平台预热后会出现在学生的“限量领券”里。'
    form.title = form.description = ''
    await load()
  } catch (e) {
    error.value = reason(e, '提交失败，请稍后重试。')
  } finally {
    busy.value = false
  }
}
watch(() => props.shop.shopId, load)
onMounted(load)
</script>

<template>
  <section class="desk-card">
    <h2>起草限量活动</h2>
    <form class="apply" @submit.prevent="submit">
      <label>标题<input v-model="form.title" maxlength="60" data-test="campaign-title" placeholder="例如 第二杯半价券" /></label>
      <label>说明<input v-model="form.description" maxlength="300" /></label>
      <div class="three">
        <label>开始<input v-model="form.startAt" type="datetime-local" /></label>
        <label>结束<input v-model="form.endAt" type="datetime-local" /></label>
        <label>券有效期至<input v-model="form.voucherExpiresAt" type="datetime-local" /></label>
      </div>
      <label>数量<input v-model.number="form.total" type="number" min="1" data-test="campaign-total" /></label>
      <button class="primary" :disabled="busy" data-test="campaign-submit">提交草稿</button>
      <p v-if="done" role="status">{{ done }}</p>
      <p v-if="error" role="alert">{{ error }}</p>
    </form>
  </section>
  <section class="desk-card">
    <h2>本店活动</h2>
    <table class="ledger">
      <thead><tr><th>活动</th><th>时间</th><th>剩余 / 总量</th><th>状态</th></tr></thead>
      <tbody>
        <tr v-for="c in list" :key="c.id" data-test="campaign-row">
          <td>{{ c.title }}</td>
          <td>{{ fmt(c.startAt) }} – {{ fmt(c.endAt) }}</td>
          <td>{{ c.remaining }} / {{ c.total }}</td>
          <td>{{ CAMPAIGN_STATE[c.state] ?? c.state }}</td>
        </tr>
        <tr v-if="!list.length"><td colspan="4" class="muted">还没有活动</td></tr>
      </tbody>
    </table>
  </section>
</template>
