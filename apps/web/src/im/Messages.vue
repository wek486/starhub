<script setup lang="ts">
import { computed } from 'vue'
import { MessageCircle } from 'lucide-vue-next'
import Chat from './Chat.vue'
import Thumb from './Thumb.vue'
import { im, loadList } from './client'
import { when, badge } from './format'
import './im.css'

// #messages shows the list; #messages/{id} opens one conversation (beside the list on desktop,
// alone on a phone).
const props = defineProps<{ route: string }>()
const current = computed(() =>
  props.route.startsWith('messages/') ? props.route.slice('messages/'.length) : '',
)
const valid = computed(() => /^[1-9][0-9]{0,18}$/.test(current.value))
</script>
<template>
  <main class="wrap inbox" :class="{ chatting: current }">
    <aside class="inbox-list" aria-label="会话列表">
      <div class="inbox-head">
        <h1>消息</h1>
        <small v-if="im.total">{{ badge(im.total) }} 条未读</small>
        <span
          class="net"
          :class="im.net"
          role="status"
          :title="im.net === 'online' ? '实时连接正常' : '正在连接实时消息'"
          >{{
            im.net === 'online' ? '在线' : im.net === 'connecting' ? '连接中' : '离线'
          }}</span
        >
      </div>
      <p v-if="im.listError" class="inbox-alert" role="alert">
        {{ im.listError }} <button @click="loadList">重试</button>
      </p>
      <p v-else-if="!im.listLoaded" class="inbox-empty">正在加载会话…</p>
      <div v-else-if="!im.conversations.length" class="inbox-empty">
        <MessageCircle :size="34" />
        <p>还没有会话。在商品详情页点击“联系卖家”开始聊天。</p>
        <a href="#" class="primary">去逛逛</a>
      </div>
      <ul v-else>
        <li v-for="c in im.conversations" :key="c.id">
          <a
            :href="'#messages/' + c.id"
            :aria-current="c.id === current ? 'page' : undefined"
            :data-conversation="c.id"
          >
            <Thumb :listing="c.listing.id" :image="c.listing.image" :alt="c.listing.title" />
            <span class="row-main">
              <span class="row-top"
                ><b>{{ c.peer.name }}</b
                ><time v-if="c.lastMessage" :datetime="c.lastMessage.createdAt">{{
                  when(c.lastMessage.createdAt)
                }}</time></span
              >
              <span class="row-listing">{{ c.listing.title }}</span>
              <span class="row-preview"
                ><template v-if="c.lastMessage"
                  ><template v-if="c.lastMessage.senderId === im.me">我：</template
                  >{{ c.lastMessage.preview }}</template
                ><template v-else>新会话，打个招呼吧</template></span
              >
            </span>
            <span v-if="c.unread" class="dot" :aria-label="c.unread + ' 条未读'">{{
              badge(c.unread)
            }}</span>
          </a>
        </li>
      </ul>
    </aside>
    <div class="chat-pane">
      <Chat v-if="current && valid" :id="current" :key="current" />
      <div v-else-if="current" class="inbox-empty" role="alert">
        会话不存在 <a href="#messages">返回消息</a>
      </div>
      <div v-else class="inbox-empty idle">
        <MessageCircle :size="40" />
        <p>选择一个会话开始聊天</p>
      </div>
    </div>
  </main>
</template>
