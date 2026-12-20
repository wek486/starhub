<script setup lang="ts">
import { onMounted, onUnmounted, ref, watch } from 'vue'
import { logout, restore, session } from './auth'
import { im, start, stop } from './im/client'
import Login from './components/Login.vue'
import ConversationList from './components/ConversationList.vue'
import Chat from './components/Chat.vue'
import AccountPanel from './components/AccountPanel.vue'

const currentId = ref('')
const restoring = ref(true)
const accountOpen = ref(false) // V0.24 个人中心

onMounted(async () => {
  try {
    await restore()
  } finally {
    restoring.value = false
  }
})
onUnmounted(() => stop())

// Binds the poller to whichever account is signed in; switching users (or signing out) tears down
// every cached timeline and timer before the next one starts, so nothing from the old account leaks.
watch(
  () => session.profile?.id,
  (id, prev) => {
    if (id === prev) return
    if (prev) stop()
    currentId.value = ''
    accountOpen.value = false
    if (id) start(id, id)
  },
)

async function signOut() {
  stop()
  await logout().catch(() => {})
}
</script>
<template>
  <main v-if="restoring" class="boot">正在连接…</main>
  <Login v-else-if="!session.profile" />
  <div v-else class="shell">
    <header class="shell-bar">
      <div class="brand">星集 <b>StarHub</b></div>
      <div class="who">
        <span class="campus">{{ session.profile.campusName }} · {{ session.profile.nickname || session.profile.username }}</span>
        <span class="net" :class="im.net">{{
          im.net === 'online' ? '在线' : im.net === 'connecting' ? '连接中' : '离线'
        }}</span>
        <button type="button" class="ghost" @click="accountOpen = true">个人中心</button>
        <button type="button" class="ghost" @click="signOut">退出登录</button>
      </div>
    </header>
    <div class="shell-body">
      <ConversationList v-model:current="currentId" />
      <Chat v-if="currentId" :id="currentId" :key="currentId" />
      <div v-else class="empty-pane">
        <img src="./campus.svg" alt="" />
        <h2>{{ im.conversations.length ? '选择一个会话开始聊天' : '欢迎来到星集' }}</h2>
        <p>{{ im.conversations.length ? '在左侧找到同学或商品，继续上次的对话。' : '在校园市集联系买家或卖家后，消息会出现在这里。' }}</p>
      </div>
    </div>
    <AccountPanel v-if="accountOpen" @close="accountOpen = false" />
  </div>
</template>
