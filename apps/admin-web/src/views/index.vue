<template>
  <main class="app-container">
    <h1>星集管理后台</h1>
    <p>{{ user.nickName }}，欢迎登录。</p>
    <p v-if="access">在校区范围页查看当前管理后台配置的演示校区。</p>
    <el-button v-if="access" type="primary" @click="$router.push('/starhub/campus')">查看校区范围</el-button>
    <p v-else>当前角色仅可查看首页与个人信息。查看校区范围需获得管理员授权。</p>
    <el-button v-hasPermi="['starhub:listing:list']" @click="$router.push('/starhub/listing')">商品审核</el-button>
  </main>
</template>
<script setup>
import useUserStore from '@/store/modules/user'
const user = useUserStore()
const access = computed(() => user.permissions.some(key => ['*:*:*', 'starhub:campus:list'].includes(key)))
</script>
