<script setup lang="ts">
import { ref, onMounted, defineAsyncComponent } from 'vue'
import { Star, ArrowRight, Monitor, X, LogOut } from 'lucide-vue-next'
import Market from './Market.vue'
import Art from './Art.vue'
import { api, login, logout, refresh, profile } from './auth'
// V0.14: the QR panel (and its encoder) loads only when someone opens the QR tab.
const QrLogin = defineAsyncComponent(() => import('./QrLogin.vue'))
// Online demo build (VITE_DEMO=1, GitHub Pages): an in-browser stand-in answers the API.
const demo = import.meta.env.VITE_DEMO === '1'
async function resetDemo() {
  ;(await import('./demo/server')).resetDemo()
}

type Device = { sid: string; name: string; loginTime: number; current: boolean }
const ready = ref(false),
  busy = ref(false),
  message = ref(''),
  warning = ref('')
const username = ref(''),
  password = ref(''),
  campus = ref(1)
const devices = ref<Device[]>([])
const mode = ref<'password' | 'qr'>('password')
const dialog = ref<HTMLDialogElement>()
onMounted(async () => {
  try {
    await refresh()
  } catch {
    message.value = '连接失败，请检查服务后重试'
  } finally {
    ready.value = true
  }
})
async function enter() {
  busy.value = true
  message.value = ''
  try {
    await login(username.value.trim(), password.value, campus.value)
    password.value = ''
  } catch (e) {
    message.value =
      e instanceof Error && !(e instanceof TypeError)
        ? e.message
        : '无法连接登录服务，请稍后重试'
  } finally {
    busy.value = false
  }
}
async function manage(sid?: string) {
  warning.value = ''
  busy.value = true
  try {
    if (!sid) {
      devices.value = []
      dialog.value?.showModal()
    } else if (sid === 'logout') {
      await logout()
      dialog.value?.close()
      return
    } else await api('/me/sessions/' + sid, { method: 'DELETE' })
    devices.value = await api<Device[]>('/me/sessions')
  } catch {
    warning.value = '操作未完成，请关闭后重试'
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <main v-if="!ready" class="wrap"><section>正在恢复登录…</section></main>
  <template v-else-if="profile">
    <Market :key="profile.id" @devices="manage()" />
    <dialog ref="dialog" aria-labelledby="device-title">
      <button class="close" aria-label="关闭" @click="dialog?.close()">
        <X />
      </button>
      <h2 id="device-title">登录设备</h2>
      <p>{{ profile.username }} · {{ profile.campusName }}</p>
      <div class="device" v-for="d in devices" :key="d.sid">
        <Monitor :size="21" />
        <div>
          {{ d.name
          }}<small>{{ new Date(d.loginTime).toLocaleString('zh-CN') }}</small>
        </div>
        <small v-if="d.current">当前设备</small>
        <button v-else :disabled="busy" @click="manage(d.sid)">移除</button>
      </div>
      <p v-if="warning" role="alert">{{ warning }}</p>
      <button class="leave" :disabled="busy" @click="manage('logout')">
        <LogOut :size="17" />退出当前设备
      </button>
    </dialog>
  </template>
  <main v-else class="login">
    <aside aria-hidden="true">
      <Art id="102" /><Art id="101" /><Art id="103" /><Art id="104" />
    </aside>
    <form @submit.prevent="enter">
      <div class="brand"><Star fill="currentColor" />星集 <b>StarHub</b></div>
      <h1>登录校园市集</h1>
      <div class="login-mode" role="tablist">
        <button type="button" role="tab" :aria-selected="mode === 'password'" data-test="mode-password"
          @click="mode = 'password'">账号登录</button>
        <button type="button" role="tab" :aria-selected="mode === 'qr'" data-test="mode-qr"
          @click="mode = 'qr'">扫码登录</button>
      </div>
      <QrLogin v-if="mode === 'qr'" />
      <template v-else>
      <label
        >所在校区<select v-model="campus">
          <option :value="1">湖畔校区</option>
          <option :value="2">松林校区</option>
        </select></label
      >
      <label
        >学生账号<input
          v-model="username"
          autocomplete="username"
          required
          placeholder="请输入账号"
          maxlength="64"
      /></label>
      <label
        >密码<input
          v-model="password"
          autocomplete="current-password"
          required
          type="password"
          placeholder="请输入密码"
          maxlength="72"
      /></label>
      <p v-if="message" role="alert">{{ message }}</p>
      <button type="submit" class="primary" :disabled="busy">
        {{ busy ? '登录中…' : '登录' }}<ArrowRight :size="18" />
      </button>
      <small v-if="demo" class="demo-hint" data-test="demo-hint">在线体验版：账号 <b>student1</b>，密码 <b>starhub</b>，湖畔校区。<br />数据只存在你的浏览器里，<a href="#" @click.prevent="resetDemo">一键重置</a>。</small>
      <small v-else>请使用校区对应的学生账号登录。</small>
      </template>
    </form>
  </main>
</template>
