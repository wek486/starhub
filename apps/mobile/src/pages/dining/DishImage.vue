<script setup lang="ts">
import { ref, watch } from 'vue'
import { diningPhoto } from '../../api'

const props=defineProps<{ id:number; enter?:boolean }>()
const emit=defineEmits<{ (event:'enter'):void }>()
const src=ref(''), failed=ref(false)
async function load() {
  const id=props.id
  failed.value=false
  src.value=''
  try {
    const path=await diningPhoto(id)
    if (props.id===id) src.value=path
  } catch { if (props.id===id) failed.value=true }
}
watch(()=>props.id,load,{immediate:true})
function preview() {
  if (failed.value) return load()
  if (props.enter) return emit('enter')
  if (src.value) uni.previewImage({urls:[src.value]})
}
</script>

<template>
  <view class="frame" @click.stop="preview">
    <image v-if="src" class="photo" :src="src" mode="aspectFill" @error="failed=true;src=''" />
    <text v-else>{{ failed?'点击重试':'加载中' }}</text>
  </view>
</template>

<style scoped>
:host { display:block; height:100%; }
.frame,.photo { width:100%; height:100%; border-radius:14rpx; }
.frame { display:flex; align-items:center; justify-content:center; background:#edf1f7; font-size:22rpx; color:#52627a; }
</style>
