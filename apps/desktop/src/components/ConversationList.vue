<script setup lang="ts">
import { im, loadList } from '../im/client'
import { badge, when } from '../im/format'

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
      <span class="net" :class="im.net">{{
        im.net === 'online' ? '在线' : im.net === 'connecting' ? '连接中' : '离线'
      }}</span>
    </div>
    <p v-if="im.listError" class="conv-alert" role="alert">
      {{ im.listError }} <button type="button" @click="loadList">重试</button>
    </p>
    <p v-else-if="!im.listLoaded" class="conv-empty">正在加载会话…</p>
    <div v-else-if="!im.conversations.length" class="conv-empty">还没有会话</div>
    <ul v-else class="conv-items">
      <li v-for="c in im.conversations" :key="c.id">
        <button type="button" :class="{ active: c.id === current }" @click="select(c.id)">
          <span
            class="thumb"
            :style="c.listing.image ? { backgroundImage: 'url(' + c.listing.image + ')' } : {}"
          ></span>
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
