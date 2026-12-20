<script setup lang="ts">
import { im, loadList } from '../im/client'
import { badge, when } from '../im/format'
import { computed, ref } from 'vue'
import { cover } from '../cover'

const keyword = ref('')
const visible = computed(() => {
  const q = keyword.value.trim().toLowerCase()
  return im.conversations.filter(c => !q || [c.peer.name, c.listing.title].some(s => s.toLowerCase().includes(q)))
})

const current = defineModel<string>('current', { default: '' })

function select(id: string) {
  current.value = id
}
</script>
<template>
  <aside class="conv-list">
    <div class="conv-head">
      <h2>消息</h2>
      <small v-if="im.total" class="conv-total">{{ badge(im.total) }} 条未读</small>
    </div>
    <label class="conv-search">
      <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true"><circle cx="10" cy="10" r="7"/><path d="m15 15 6 6"/></svg>
      <input v-model="keyword" type="search" placeholder="搜索同学或商品" aria-label="搜索同学或商品" maxlength="80" />
    </label>
    <p v-if="im.listError" class="conv-alert" role="alert">
      {{ im.listError }} <button type="button" @click="loadList">重试</button>
    </p>
    <p v-else-if="!im.listLoaded" class="conv-empty">正在加载会话…</p>
    <div v-else-if="!im.conversations.length" class="conv-empty">还没有会话</div>
    <p v-else-if="!visible.length" class="conv-empty">没有匹配的会话</p>
    <ul v-else class="conv-items">
      <li v-for="c in visible" :key="c.id">
        <button type="button" :class="{ active: c.id === current }" @click="select(c.id)">
          <span
            class="thumb"
            :style="cover(c.listing)"
          >{{ cover(c.listing) ? '' : c.peer.name.slice(0,1) }}</span>
          <span class="row-main">
            <span class="row-top">
              <b>{{ c.peer.name }}</b>
              <time v-if="c.lastMessage">{{ when(c.lastMessage.createdAt) }}</time>
            </span>
            <span class="row-listing">{{ c.listing.title }}</span>
            <span class="row-preview">
              <template v-if="c.lastMessage">
                <template v-if="c.lastMessage.senderId === im.me">我：</template>{{ c.lastMessage.preview }}
              </template>
              <template v-else>新会话，打个招呼吧</template>
            </span>
          </span>
          <span v-if="c.unread" class="dot">{{ badge(c.unread) }}</span>
        </button>
      </li>
    </ul>
  </aside>
</template>
