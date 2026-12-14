<template>
  <main class="app-container">
    <h2>校区范围</h2>
    <p>当前管理后台配置的演示校区。此页仅供查看。</p>
    <el-table :data="campuses" v-loading="loading">
      <el-table-column prop="id" label="校区编号" />
      <el-table-column prop="name" label="校区名称" />
    </el-table>
  </main>
</template>
<script setup>
import request from '@/utils/request'
const campuses = ref([])
const loading = ref(true)
onMounted(async () => {
  try {
    const { data } = await request({ url: '/starhub/campus', method: 'get' })
    campuses.value = data
  } finally {
    loading.value = false
  }
})
</script>
