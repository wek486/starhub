<script setup>
import useUserStore from '@/store/modules/user'
import { ArrowRight, Money, School, ShoppingBag, Monitor, ChatLineSquare, Shop, Bicycle, Tickets, House } from '@element-plus/icons-vue'

const user = useUserStore()
const sections = [
  ['payment', Money, '支付中心', '查看流水、退款与异常订单'],
  ['reconcile', Monitor, '对账与异常', '核对业务记录，跟进异常'],
  ['listing', ShoppingBag, '商品审核', '审核校园市集商品'],
  ['campus', School, '校区范围', '查看可管理的校区'],
  ['merchant', House, '学生开店管理', '审核学生开店申请'],
  ['shops', Shop, '商家管理', '查看店铺与经营状态'],
  ['post', ChatLineSquare, '社区内容审核', '处理校园社区内容'],
  ['runner', Bicycle, '跑腿员审核', '审核跑腿员申请'],
  ['campaign', Tickets, '限量活动', '管理校园限量活动']
]
const visible = computed(() => sections.filter(([key]) =>
  user.permissions.includes('*:*:*') || user.permissions.includes('starhub:' + key + ':list')))
</script>

<template>
  <main class="app-container workspace">
    <header>
      <p>星集管理后台</p>
      <h1>{{ user.nickName }}，欢迎回来</h1>
    </header>
    <h2 v-if="visible.length">业务管理</h2>
    <p v-else>当前角色仅可查看首页与个人信息。请联系管理员开通业务权限。</p>
    <nav aria-label="星集业务管理">
      <router-link v-for="[key, icon, title, hint] in visible" :key="key" :to="'/starhub/' + key">
        <el-icon class="symbol"><component :is="icon" /></el-icon>
        <span><strong>{{ title }}</strong><small>{{ hint }}</small></span>
        <el-icon class="arrow"><ArrowRight /></el-icon>
      </router-link>
    </nav>
  </main>
</template>

<style scoped>
.workspace { max-width: 1280px; margin: auto; padding: clamp(16px, 3vw, 44px); }
header { padding: 30px; border-radius: 16px; background: #17365b; color: white; }
header p { color: #aed8ff; margin: 0 0 12px; font-weight: 600; letter-spacing: 2px; }
h1 { color: inherit; margin: 0; font-size: clamp(21px, 3vw, 30px); overflow-wrap: anywhere; }
h2 { font-size: 18px; margin: 32px 0 16px; }
nav { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 285px),1fr)); gap: 14px; }
nav a { display: flex; align-items: center; gap: 14px; padding: 22px 16px; border-radius: 12px; background: var(--el-bg-color); border: 1px solid var(--el-border-color-light); }
nav a:is(:hover,:focus-visible) { border-color: var(--el-color-primary); color: var(--el-color-primary); box-shadow: 0 6px 18px #17365b0d; }
.symbol { color: var(--el-color-primary); background: var(--el-color-primary-light-9); border-radius: 12px; width: 44px; height: 44px; font-size: 23px; flex-shrink: 0; }
small { display: block; margin-top: 7px; color: var(--el-text-color-regular); font-size: 13px; line-height: 1.5; }
.arrow { margin-left: auto; }
@media (prefers-reduced-motion: no-preference) {
  nav a, .arrow { transition: translate .18s, box-shadow .18s, border-color .18s; }
  nav a:hover { translate: 0 -3px; }
  nav a:hover .arrow { translate: 3px 0; }
}
</style>
