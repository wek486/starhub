<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { api } from '../auth'
import { reason, shopPath, type Shop, type Staff } from './types'

// Manager only: invite codes are shown once (the server keeps only a hash); disabling a staff member
// takes effect on their next redemption, which re-checks membership inside its transaction.
const props = defineProps<{ shop: Shop }>()
const staff = ref<Staff[]>([])
const invite = ref<{ code: string; expiresAtLocal: string }>()
const busy = ref(false),
  error = ref('')

async function load() {
  try {
    staff.value = await api<Staff[]>(shopPath(props.shop, '/staff'))
  } catch (e) {
    error.value = reason(e, '店员列表加载失败。')
  }
}
async function run(path: string, then?: (v: unknown) => void) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const v = await api(shopPath(props.shop, path), { method: 'POST' })
    then?.(v)
    await load()
  } catch (e) {
    error.value = reason(e, '操作失败，请稍后重试。')
  } finally {
    busy.value = false
  }
}
const newInvite = () => run('/invites', (v) => (invite.value = v as { code: string; expiresAtLocal: string }))
const toggle = (s: Staff) => run(`/staff/${s.userId}/${s.state === 'ACTIVE' ? 'disable' : 'enable'}`)
watch(() => props.shop.shopId, () => { invite.value = undefined; load() })
onMounted(load)
</script>

<template>
  <section class="desk-card">
    <div class="row-between">
      <h2>店员</h2>
      <button class="primary" :disabled="busy" data-test="new-invite" @click="newInvite">生成邀请码</button>
    </div>
    <p v-if="invite" class="invite" role="status">
      邀请码 <b class="code" data-test="invite">{{ invite.code }}</b>，{{ invite.expiresAtLocal }} 前有效，只能使用一次。关闭后无法再次查看。
    </p>
    <p v-if="error" role="alert">{{ error }}</p>
    <table class="ledger">
      <thead><tr><th>账号</th><th>角色</th><th>状态</th><th></th></tr></thead>
      <tbody>
        <tr v-for="s in staff" :key="s.userId" data-test="staff-row">
          <td>{{ s.name || '#' + s.userId }}<small v-if="s.me" class="muted">（我）</small></td>
          <td>{{ s.role === 'MANAGER' ? '店长' : '店员' }}</td>
          <td><span class="pill" :class="s.state">{{ s.state === 'ACTIVE' ? '在岗' : '已停用' }}</span></td>
          <td>
            <button v-if="s.role === 'STAFF'" class="link" :disabled="busy" :data-test="'toggle-' + s.name" @click="toggle(s)">
              {{ s.state === 'ACTIVE' ? '停用' : '恢复' }}
            </button>
          </td>
        </tr>
      </tbody>
    </table>
  </section>
</template>
