<script setup lang="ts">
import { ref, watch } from 'vue'
import { ArrowLeft } from 'lucide-vue-next'
import { api, failure } from './auth'
import Avatar from './Avatar.vue'
import Photo from './Photo.vue'
import Art from './Art.vue'
import { GENDER, displayName, type Homepage } from './account'

// V0.24 #user/<id>: a student's homepage. What it shows follows the owner's privacy settings and
// block list; the server decides, this page only renders.
const props = defineProps<{ userId: string }>()
const page = ref<Homepage>()
const problem = ref('')
const busy = ref(false)
const money = (p: number) => Number((p / 100).toFixed(2))

watch(
  () => props.userId,
  async (id) => {
    problem.value = ''
    page.value = undefined
    try {
      page.value = await api<Homepage>('/users/' + encodeURIComponent(id))
    } catch (e) {
      problem.value = e instanceof Error && e.message === '404' ? '这个主页不存在或暂不可见' : failure(e, '主页加载失败，请稍后重试')
    }
  },
  { immediate: true },
)

async function toggleBlock() {
  const p = page.value
  if (!p || busy.value) return
  const blocking = !p.blockedByMe
  if (blocking && !confirm('拉黑 ' + displayName(p) + '？\n拉黑后双方不能再发起会话或发消息，对方看不到你的主页。可在“隐私与黑名单”中移出。')) return
  busy.value = true
  problem.value = ''
  try {
    await api('/me/blocks/' + p.id, { method: blocking ? 'PUT' : 'DELETE' })
    p.blockedByMe = blocking
  } catch (e) {
    problem.value = failure(e)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <main class="wrap account-center">
    <a class="back" href="#"><ArrowLeft :size="20" />返回市集</a>
    <p v-if="problem" class="ac-error" role="alert">{{ problem }}</p>
    <template v-if="page">
      <div class="ac-head">
        <Avatar :id="page.avatar" :name="displayName(page)" :size="80" />
        <div>
          <h1 data-test="home-name">{{ displayName(page) }}</h1>
          <small>星集号 {{ page.username }}{{ page.campusName ? ' · ' + page.campusName : '' }}<template v-if="page.gender !== 'UNKNOWN'"> · {{ GENDER[page.gender] }}</template></small>
        </div>
        <template v-if="page.self">
          <a href="#account">编辑资料</a>
          <a href="#account/privacy">隐私设置</a>
        </template>
        <button v-else class="ac-link" :class="{ danger: !page.blockedByMe }" :disabled="busy" data-test="toggle-block" @click="toggleBlock">
          {{ page.blockedByMe ? '移出黑名单' : '拉黑' }}</button>
      </div>
      <p v-if="page.limited" class="ac-card">对方设置了主页可见范围，你只能看到昵称和头像。</p>
      <template v-else>
        <p v-if="page.bio" class="ac-card ac-bio">{{ page.bio }}</p>
        <h2 class="ac-section">在售商品</h2>
        <div class="grid">
          <article v-for="l in page.listings" :key="l.id">
            <a :href="'#' + l.id">
              <Photo v-if="l.image" :id="l.image" :alt="l.title" /><Art v-else :id="l.id" />
              <h2>{{ l.title }}</h2>
              <div class="meta"><strong>¥ {{ money(l.priceCent) }}</strong></div>
            </a>
          </article>
        </div>
        <p v-if="!page.listings.length" class="ac-empty">暂无可展示的在售商品</p>
      </template>
    </template>
  </main>
</template>
