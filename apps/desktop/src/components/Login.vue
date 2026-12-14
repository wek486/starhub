<script setup lang="ts">
import { ref } from 'vue'
import { login } from '../auth'
import { errorText } from '../im/format'

const username = ref('')
const password = ref('')
const campusId = ref(1)
const busy = ref(false)
const message = ref('')

async function submit() {
  if (busy.value || !username.value.trim() || !password.value) return
  busy.value = true
  message.value = ''
  try {
    await login(username.value.trim(), password.value, campusId.value)
  } catch (e) {
    message.value = errorText(e, '校区、账号或密码不正确')
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <main class="login">
    <form class="login-card" @submit.prevent="submit">
      <div class="brand">星集 <b>StarHub</b></div>
      <h1>登录校园市集</h1>
      <label
        >所在校区
        <select v-model.number="campusId">
          <option :value="1">湖畔校区</option>
          <option :value="2">松林校区</option>
        </select>
      </label>
      <label
        >账号
        <input v-model="username" autocomplete="username" placeholder="学号或用户名" />
      </label>
      <label
        >密码
        <input v-model="password" type="password" autocomplete="current-password" placeholder="密码" />
      </label>
      <p v-if="message" class="login-error" role="alert">{{ message }}</p>
      <button class="primary" type="submit" :disabled="busy || !username.trim() || !password">
        {{ busy ? '登录中…' : '登录' }}
      </button>
    </form>
  </main>
</template>
