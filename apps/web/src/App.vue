<script setup lang="ts">
import { ref, onMounted, defineAsyncComponent } from 'vue'
import { Star, ArrowRight } from 'lucide-vue-next'
import Market from './Market.vue'
import Art from './Art.vue'
import { login, refresh, profile, publicPost } from './auth'
import { passwordProblem } from './account'
// V0.14: the QR panel (and its encoder) loads only when someone opens the QR tab.
const QrLogin = defineAsyncComponent(() => import('./QrLogin.vue'))
// Online demo build (VITE_DEMO=1, GitHub Pages): an in-browser stand-in answers the API.
const demo = import.meta.env.VITE_DEMO === '1'
async function resetDemo() {
  ;(await import('./demo/server')).resetDemo()
}

const ready = ref(false),
  busy = ref(false),
  message = ref('')
const username = ref(''),
  password = ref(''),
  campus = ref(1)
const mode = ref<'password' | 'qr' | 'forgot'>('password')
// V0.24 password recovery with the verified email; the server answers the same for any pair.
const email = ref(''),
  code = ref(''),
  newPassword = ref(''),
  codeSent = ref(false),
  hint = ref('')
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
  if (mode.value === 'forgot') return forgot()
  if (busy.value || mode.value !== 'password') return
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
async function forgot() {
  if (busy.value) return
  message.value = hint.value = ''
  const name = username.value.trim()
  try {
    busy.value = true
    if (!codeSent.value) {
      if (!name || !email.value.trim()) throw Error('请填写账号和已绑定的邮箱')
      await publicPost('/auth/password/forgot', { username: name, email: email.value.trim() })
      codeSent.value = true
      hint.value = '如果账号与邮箱匹配，验证码已发送，10 分钟内有效。'
      return
    }
    if (!/^\d{6}$/.test(code.value)) throw Error('请输入 6 位验证码')
    const problem = passwordProblem(newPassword.value, name)
    if (problem) throw Error(problem)
    await publicPost('/auth/password/reset', { username: name, email: email.value.trim(), code: code.value, password: newPassword.value })
    mode.value = 'password'
    codeSent.value = false
    code.value = newPassword.value = ''
    hint.value = '密码已重置，所有设备已退出，请用新密码登录。'
  } catch (e) {
    message.value = e instanceof TypeError ? '无法连接服务，请稍后重试' : (e as Error).message
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <main v-if="!ready" class="wrap"><section>正在恢复登录…</section></main>
  <template v-else-if="profile">
    <p v-if="profile.deleteAfter" class="deletion-bar" role="status">
      账号将于 {{ new Date(profile.deleteAfter).toLocaleString('zh-CN') }} 注销，<a href="#account/security">撤销注销</a>
    </p>
    <Market :key="profile.id" />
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
        <button type="button" role="tab" :aria-selected="mode === 'qr'" :disabled="busy" data-test="mode-qr"
          @click="mode = 'qr'">小程序扫码登录</button>
      </div>
      <QrLogin v-if="mode === 'qr'" />
      <template v-else-if="mode === 'forgot'">
        <h2 class="forgot-title">找回密码</h2>
        <label>学生账号<input v-model="username" autocomplete="username" maxlength="64" placeholder="请输入账号" data-test="forgot-username" /></label>
        <label>已绑定的邮箱<input v-model="email" type="email" autocomplete="email" maxlength="254" placeholder="name@example.com" :disabled="codeSent" data-test="forgot-email" /></label>
        <template v-if="codeSent">
          <label>验证码<input v-model="code" inputmode="numeric" maxlength="6" placeholder="6 位验证码" data-test="forgot-code" /></label>
          <label>新密码<input v-model="newPassword" type="password" autocomplete="new-password" maxlength="64" placeholder="8～64 位，字母、数字、符号至少两种" data-test="forgot-password" /></label>
        </template>
        <p v-if="message" role="alert">{{ message }}</p>
        <small v-if="hint" class="forgot-hint" role="status">{{ hint }}</small>
        <button type="submit" class="primary" :disabled="busy" data-test="forgot-submit">
          {{ codeSent ? '重置密码' : '发送验证码' }}<ArrowRight :size="18" />
        </button>
        <small>没有绑定邮箱？请在小程序用微信登录后，在“账号与安全”中设置密码。<a href="#" @click.prevent="mode = 'password'; message = ''">返回登录</a></small>
      </template>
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
      <small v-if="hint" class="forgot-hint" role="status">{{ hint }}</small>
      <button type="submit" class="primary" :disabled="busy">
        {{ busy ? '登录中…' : '登录' }}<ArrowRight :size="18" />
      </button>
      <small v-if="demo" class="demo-hint" data-test="demo-hint">在线体验版：账号 <b>student1</b>，密码 <b>starhub</b>，湖畔校区。<br />数据只存在你的浏览器里，<a href="#" @click.prevent="resetDemo">一键重置</a>。</small>
      <small v-else>请使用校区对应的学生账号登录。<a href="#" data-test="forgot-link" @click.prevent="mode = 'forgot'; message = ''; hint = ''">忘记密码？</a></small>
      </template>
    </form>
  </main>
</template>
