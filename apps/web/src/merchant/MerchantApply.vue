<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { api } from '../auth'
import { CATEGORIES, reason, type Application } from './types'

// Shown to accounts that are not a member of any shop: join with a manager's invite code, or apply
// to open a shop (reviewed in RuoYi). The submit key survives a retry of the same form.
const emit = defineEmits<{ joined: [] }>()
const apps = ref<Application[]>([])
const code = ref('')
const joinError = ref('')
const form = reactive({ shopName: '', category: 'FOOD', address: '', intro: '' })
const busy = ref(false)
const error = ref('')
const stateText = { PENDING: '审核中', APPROVED: '已开通', REJECTED: '未通过', WITHDRAWN: '已撤回' }

async function load() {
  try {
    apps.value = await api<Application[]>('/merchant/applications')
  } catch {
    apps.value = []
  }
}
const open = () => apps.value.find((a) => a.state === 'PENDING' || a.state === 'APPROVED')

async function join() {
  if (busy.value) return
  busy.value = true
  joinError.value = ''
  try {
    await api('/merchant/invites/join', { method: 'POST', body: JSON.stringify({ code: code.value }) })
    emit('joined')
  } catch (e) {
    joinError.value = reason(e, '加入失败，请稍后重试。')
  } finally {
    busy.value = false
  }
}
async function submit() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  const key = sessionStorage.getItem('merchant-apply') ?? crypto.randomUUID()
  sessionStorage.setItem('merchant-apply', key)
  try {
    await api('/merchant/applications', { method: 'POST', headers: { 'Idempotency-Key': key }, body: JSON.stringify(form) })
    sessionStorage.removeItem('merchant-apply')
    await load()
  } catch (e) {
    const s = e instanceof Error && 'status' in e ? Number(e.status) : 0
    if (s >= 400 && s < 500) sessionStorage.removeItem('merchant-apply')
    error.value = reason(e, '提交失败，请稍后重试；再次提交不会重复申请。')
  } finally {
    busy.value = false
  }
}
async function withdraw(a: Application) {
  busy.value = true
  try {
    await api(`/merchant/applications/${a.id}/withdraw`, { method: 'POST' })
    await load()
  } catch (e) {
    error.value = reason(e, '撤回失败。')
  } finally {
    busy.value = false
  }
}
onMounted(load)
</script>

<template>
  <section class="desk-card">
    <h2>加入门店</h2>
    <p class="muted">店长在“店员”页生成 10 位邀请码，一个码只能加入一人，24 小时内有效。</p>
    <form class="inline" @submit.prevent="join">
      <input v-model="code" data-test="invite-code" maxlength="14" autocomplete="off" placeholder="输入邀请码" aria-label="邀请码" />
      <button class="primary" :disabled="busy || code.trim().length < 10">加入</button>
    </form>
    <p v-if="joinError" role="alert">{{ joinError }}</p>
  </section>

  <section class="desk-card">
    <h2>申请开店</h2>
    <template v-if="open()">
      <p data-test="application-state">
        <b>{{ open()!.shopName }}</b> · {{ CATEGORIES[open()!.category] }} ·
        <span class="pill" :class="open()!.state">{{ stateText[open()!.state] }}</span>
      </p>
      <p class="muted">{{ open()!.state === 'PENDING' ? '平台审核通过后，你会成为这家店的店长。' : '门店已开通，刷新页面进入工作台。' }}</p>
      <button v-if="open()!.state === 'PENDING'" class="link" :disabled="busy" @click="withdraw(open()!)">撤回申请</button>
    </template>
    <form v-else class="apply" @submit.prevent="submit">
      <p v-for="a in apps.filter((x) => x.state === 'REJECTED').slice(0, 1)" :key="a.id" class="muted">
        上次申请“{{ a.shopName }}”未通过：{{ a.reviewReason }}
      </p>
      <label>店名<input v-model="form.shopName" maxlength="30" data-test="apply-name" /></label>
      <label>经营类别
        <select v-model="form.category"><option v-for="(t, k) in CATEGORIES" :key="k" :value="k">{{ t }}</option></select>
      </label>
      <label>地址<input v-model="form.address" maxlength="60" data-test="apply-address" /></label>
      <label>介绍<textarea v-model="form.intro" maxlength="300" rows="3" data-test="apply-intro" placeholder="经营内容、营业时间、学生优惠（至少 10 个字）" /></label>
      <button class="primary" :disabled="busy" data-test="apply-submit">提交申请</button>
      <p v-if="error" role="alert">{{ error }}</p>
    </form>
  </section>
</template>
