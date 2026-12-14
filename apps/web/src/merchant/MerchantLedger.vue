<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { api } from '../auth'
import { day, reason, shopPath, type Ledger, type LedgerRow, type Shop } from './types'

// Redemption ledger of one shop: the manager sees every row, staff only their own. Dates are calendar
// days in the shop's time zone; "load more" follows the server cursor, so no row repeats.
const props = defineProps<{ shop: Shop }>()
const from = ref(day(-6)),
  to = ref(day())
const rows = ref<LedgerRow[]>([])
const meta = ref<Ledger>()
const busy = ref(false),
  error = ref('')

async function load(more = false) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const q = new URLSearchParams({ from: from.value, to: to.value, limit: '20' })
    if (more && meta.value?.nextCursor) q.set('cursor', meta.value.nextCursor)
    const page = await api<Ledger>(shopPath(props.shop, '/ledger?' + q))
    rows.value = more ? [...rows.value, ...page.items] : page.items
    meta.value = page
  } catch (e) {
    error.value = reason(e, '流水加载失败，请稍后重试。')
  } finally {
    busy.value = false
  }
}
watch(() => props.shop.shopId, () => load())
onMounted(load)
</script>

<template>
  <section class="desk-card">
    <form class="range" @submit.prevent="load()">
      <label>从<input v-model="from" type="date" data-test="ledger-from" /></label>
      <label>到<input v-model="to" type="date" data-test="ledger-to" /></label>
      <button class="primary" :disabled="busy">查询</button>
    </form>
    <p v-if="meta" class="muted" data-test="ledger-total">
      {{ meta.from }} 至 {{ meta.to }}（{{ shop.timezone }}）共 <b>{{ meta.total }}</b> 笔核销{{ meta.ownOnly ? '，仅显示你本人核销的记录' : '' }}
    </p>
    <p v-if="error" role="alert">{{ error }}</p>
    <div class="table-wrap">
      <table class="ledger">
        <thead><tr><th>核销时间</th><th>活动</th><th>券码</th><th>店员</th></tr></thead>
        <tbody>
          <tr v-for="r in rows" :key="r.redemptionId" data-test="ledger-row">
            <td>{{ r.redeemedAtLocal }}</td>
            <td>{{ r.campaignTitle }}</td>
            <td class="code">{{ r.code }}</td>
            <td>{{ r.staffName || '#' + r.staffUserId }}</td>
          </tr>
          <tr v-if="!rows.length && !busy"><td colspan="4" class="muted">这段时间没有核销记录。</td></tr>
        </tbody>
      </table>
    </div>
    <button v-if="meta?.nextCursor" class="link" :disabled="busy" data-test="ledger-more" @click="load(true)">加载更多</button>
  </section>
</template>
